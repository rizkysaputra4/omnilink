package com.omnilink.android.terminal

import com.omnilink.android.terminal.LiveInput.PAD
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveInputTest {
    private val del = "\u007f"
    private fun keys(before: String, after: String) = LiveInput.keys(PAD + before, PAD + after)

    @Test fun typing() = assertEquals("c", keys("ab", "abc"))

    @Test fun backspace() = assertEquals(del, keys("ab", "a"))

    @Test fun autocorrectReplacesOnlyWhatChanged() = assertEquals(del + del + "he", keys("teh", "the"))

    @Test fun emojiIsOneBackspace() = assertEquals(del, keys("a😀", "a"))

    @Test fun backspaceInEmptyFieldStillReachesThePc() {
        var field = PAD
        repeat(PAD.length) {
            val next = field.dropLast(1)
            assertEquals(del, LiveInput.keys(field, next))
            field = next
        }
    }

    @Test fun typingAfterDeletingPadding() {
        val field = PAD.dropLast(3)
        assertEquals("x", LiveInput.keys(field, field + "x"))
        assertEquals("x", LiveInput.strip(field + "x"))
    }

    @Test fun wipingTheFieldDeletesItsTextAndALittleMore() =
        assertEquals(del.repeat(2 + 8), LiveInput.keys(PAD + "ab", ""))
}
