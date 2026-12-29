package com.omnilink.android.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalScreenTest {
    private val esc = "\u001b"
    private fun screen(cols: Int = 20, rows: Int = 5) = TerminalScreen(viewportCols = cols, viewportRows = rows)
    private fun TerminalScreen.lines() = renderedLines.map { it.text.text.trimEnd() }

    @Test fun wrappedHistoryIsJoinedAgain() {
        val s = screen(cols = 10, rows = 3)
        s.feed("abcdefghijklmno\r\none\r\ntwo\r\nthree")
        assertEquals(listOf("abcdefghijklmno", "one", "two", "three"), s.lines())
        assertEquals("abcdefghijklmno\none\ntwo\nthree", s.getPlainText())
    }

    @Test fun scrollRegionLeavesTheRestAlone() {
        val s = screen()
        s.feed("1\r\n2\r\n3\r\n4\r\n5$esc[2;4r$esc[4;1H\nnew")
        assertEquals(listOf("1", "3", "4", "new", "5"), s.lines())
    }

    @Test fun reverseIndexScrollsDownAtTheTop() {
        val s = screen(rows = 3)
        s.feed("1\r\n2\r\n3$esc[H${esc}Mtop")
        assertEquals(listOf("top", "1", "2"), s.lines())
    }

    @Test fun insertAndDeleteCharacters() {
        val s = screen()
        s.feed("abcdef$esc[1;3H$esc[2P$esc[1;2H$esc[@X")
        assertEquals("aXbef", s.lines()[0])
    }

    @Test fun wideCharactersTakeTwoColumns() {
        val s = screen()
        s.feed("✅ok$esc[1;3HOK")
        assertEquals("✅OK", s.lines()[0])
    }

    @Test fun keyboardProtocolSequencesAreNotColours() {
        val s = screen()
        s.feed("$esc[>4;2m$esc[>1u$esc[<u$esc[?2026hplain")
        assertEquals("plain", s.lines()[0])
        assertEquals(screen().apply { feed("plain") }.renderedLines, s.renderedLines)
    }

    @Test fun resetInterruptsACutOffSequence() {
        val s = screen()
        s.feed("old$esc[3")
        s.feed("${esc}cnew")
        assertEquals(listOf("new"), s.lines())
    }

    @Test fun sequencesMaySpanChunks() {
        val s = screen()
        "a$esc[31mb$esc]0;title\u0007c".forEach { s.feed(it.toString()) }
        assertEquals("abc", s.lines()[0])
    }

    @Test fun fullScreenProgramsKeepShellHistoryAside() {
        val s = screen(rows = 3)
        s.feed("1\r\n2\r\n3\r\n4")
        s.feed("$esc[?1049h$esc[Happ")
        assertEquals("app", s.lines()[0])
        assertTrue(s.programScrolls)
        assertEquals("$esc[A$esc[A$esc[A", s.wheelInput(up = true))
        s.feed("$esc[?1000;1006h")
        assertEquals("$esc[<65;10;1M", s.wheelInput(up = false))
        s.feed("$esc[?1000;1006l$esc[?1049l")
        assertEquals(listOf("1", "2", "3", "4"), s.lines())
        assertFalse(s.programScrolls)
        assertNull(s.wheelInput(up = true))
    }

    @Test fun snapshotAfterResizeReplacesEverything() {
        val s = screen()
        s.feed("stale\r\nstale")
        s.resize(30, 4)
        s.feed("${esc}cfresh\r\n\r\n\r\n$esc[1;6H")
        assertEquals(listOf("fresh"), s.lines())
        assertEquals(30, s.cols)
    }

    @Test fun cursorIsDrawnWhereItIs() {
        val s = screen()
        s.feed("abc$esc[1;2H")
        assertEquals("abc", s.renderedLines[0].text.text)
        assertTrue(s.renderedLines[0].text.spanStyles.any { it.start == 1 && it.end == 2 })
    }
}
