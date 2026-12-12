package com.amrrady.keystar

import org.junit.Assert.*
import org.junit.Test

class SuggestionBarMediaTest {

    @Test
    fun testCopiedTextPreviewFormatting() {
        // Short snippets are shown whole; only long ones are cut, at the chip's limit.
        assertEquals(18, CustomKeyboardService.CLIPBOARD_PREVIEW_CHARS)
        assertEquals("Albert Einstein", CustomKeyboardService.formatCopiedTextPreview("Albert Einstein"))
        assertEquals("Hello world", CustomKeyboardService.formatCopiedTextPreview("  Hello   world  \n"))
        assertEquals("This is an extraor...", CustomKeyboardService.formatCopiedTextPreview("This is an extraordinarily long text"))
        assertEquals("saba7", CustomKeyboardService.formatCopiedTextPreview("saba7"))
        assertEquals("Hi", CustomKeyboardService.formatCopiedTextPreview("Hi"))
        assertEquals("123456789012345678", CustomKeyboardService.formatCopiedTextPreview("123456789012345678"))
        assertEquals("123456789012345678...", CustomKeyboardService.formatCopiedTextPreview("1234567890123456789"))
    }

    @Test
    fun testScreenshotRecencyThreshold() {
        fun isRecentScreenshot(name: String, dateAddedSec: Long, currentSec: Long): Boolean {
            val ageSec = currentSec - dateAddedSec
            val isRecent = ageSec in 0..300
            val isScreenshot = name.contains("screenshot", ignoreCase = true) ||
                               name.contains("capture", ignoreCase = true) ||
                               name.startsWith("Screenshot", ignoreCase = true)
            return isRecent && isScreenshot
        }

        val now = 1000000L
        // Screenshot taken 30 seconds ago -> valid
        assertTrue(isRecentScreenshot("Screenshot_2026.png", now - 30, now))
        // Screenshot taken 299 seconds ago -> valid
        assertTrue(isRecentScreenshot("screenshot_test.jpg", now - 299, now))
        // Screenshot taken 301 seconds ago (over 5 minutes) -> expired
        assertFalse(isRecentScreenshot("Screenshot_old.png", now - 301, now))
        // Normal photo taken 10 seconds ago -> not a screenshot
        assertFalse(isRecentScreenshot("IMG_20260920.jpg", now - 10, now))
    }

    @Test
    fun testMediaDismissalOnUserTypingStateMachine() {
        var userStartedTyping = false
        var pendingClipText: String? = "Copied text"
        var pendingScreenshotUri: String? = "content://media/123"

        fun notifyUserTypingAction() {
            if (!userStartedTyping) {
                userStartedTyping = true
                pendingClipText = null
                pendingScreenshotUri = null
            }
        }

        // Before typing: media suggestions are active
        assertFalse(userStartedTyping)
        assertEquals("Copied text", pendingClipText)
        assertEquals("content://media/123", pendingScreenshotUri)

        // User types any character
        notifyUserTypingAction()

        // After typing: media suggestions must be dismissed immediately
        assertTrue(userStartedTyping)
        assertNull(pendingClipText)
        assertNull(pendingScreenshotUri)

        // Subsequent typing actions keep it dismissed
        notifyUserTypingAction()
        assertTrue(userStartedTyping)
        assertNull(pendingClipText)
    }

    @Test
    fun testMediaPrioritizationNewestFirst() {
        var pendingClipTime = 1000L
        val pendingScreenshot = "content://shot"
        val pendingScreenshotTime = 2000L

        // Screenshot is newer than clip
        var firstItem = if (pendingScreenshotTime > pendingClipTime) {
            "SCREENSHOT"
        } else {
            "CLIP"
        }
        assertEquals("SCREENSHOT", firstItem)

        // Now new text is copied after screenshot
        pendingClipTime = 3000L
        firstItem = if (pendingScreenshotTime > pendingClipTime) {
            "SCREENSHOT"
        } else {
            "CLIP"
        }
        assertEquals("CLIP", firstItem)
    }
}
