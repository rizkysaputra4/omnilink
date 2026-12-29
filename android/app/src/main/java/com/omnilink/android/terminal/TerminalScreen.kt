package com.omnilink.android.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import kotlin.math.max
import kotlin.math.min

private val DefaultFg = Color(0xFFD4D9E2)
private val ScreenBg = Color(0xFF08090D)

/** Cell attributes. `Color.Unspecified` means the terminal's default. */
data class CellStyle(
    val fg: Color = Color.Unspecified,
    val bg: Color = Color.Unspecified,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val inverse: Boolean = false
) {
    val span: SpanStyle by lazy(LazyThreadSafetyMode.PUBLICATION) {
        var f = fg
        var b = bg
        if (inverse) {
            f = if (bg == Color.Unspecified) ScreenBg else bg
            b = if (fg == Color.Unspecified) DefaultFg else fg
        }
        if (dim) f = (if (f == Color.Unspecified) DefaultFg else f).copy(alpha = 0.6f)
        val decorations = listOfNotNull(
            TextDecoration.Underline.takeIf { underline },
            TextDecoration.LineThrough.takeIf { strike }
        )
        SpanStyle(
            color = f,
            background = b,
            fontWeight = if (bold) FontWeight.Bold else null,
            fontStyle = if (italic) androidx.compose.ui.text.font.FontStyle.Italic else null,
            textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations)
        )
    }

    companion object {
        val Default = CellStyle()
    }
}

/** A line ready to draw. [cells] is its width in terminal columns. */
data class RenderedLine(val text: AnnotatedString, val cells: Int)

/** One screen row. The second half of a double-width character holds an empty string. */
private class Row(cols: Int) {
    val text = Array(cols) { " " }
    val style = Array(cols) { CellStyle.Default }

    /** The line continues on the next row because it hit the right edge. */
    var wrapped = false

    fun set(col: Int, t: String, s: CellStyle) {
        if (col !in text.indices) return
        // Overwriting half of a wide character blanks the other half.
        if (text[col].isEmpty() && t.isNotEmpty() && col > 0) text[col - 1] = " "
        if (col + 1 < text.size && text[col + 1].isEmpty()) text[col + 1] = " "
        text[col] = t
        style[col] = s
    }

    fun clear(from: Int, toExclusive: Int, s: CellStyle) {
        for (c in max(0, from) until min(toExclusive, text.size)) set(c, " ", s)
        if (toExclusive >= text.size) wrapped = false
    }

    fun insert(col: Int, n: Int, s: CellStyle) {
        for (c in text.size - 1 downTo col) {
            text[c] = if (c - n >= col) text[c - n] else " "
            style[c] = if (c - n >= col) style[c - n] else s
        }
        wrapped = false
    }

    fun delete(col: Int, n: Int, s: CellStyle) {
        for (c in col until text.size) {
            text[c] = if (c + n < text.size) text[c + n] else " "
            style[c] = if (c + n < text.size) style[c + n] else s
        }
        wrapped = false
    }

    /** Columns in use: up to the last visible character, or all of them if the row wraps. */
    fun used(): Int {
        if (wrapped) return text.size
        var n = text.size
        while (n > 0 && text[n - 1] == " " && style[n - 1].bg == Color.Unspecified && !style[n - 1].inverse) n--
        return n
    }

    fun isBlank() = used() == 0

    fun plain(): String = text.copyOf(used()).joinToString("").let { if (wrapped) it else it.trimEnd() }

    fun render(cursorCol: Int = -1): RenderedLine {
        val n = max(used(), cursorCol + 1)
        val line = buildAnnotatedString {
            var c = 0
            while (c < n) {
                val start = c
                val s = style[c]
                val sb = StringBuilder()
                while (c < n && style[c] == s && (c == start || (c != cursorCol && start != cursorCol))) {
                    sb.append(text[c])
                    c++
                }
                val span = if (start == cursorCol) s.copy(inverse = !s.inverse).span else s.span
                withStyle(span) { append(sb.toString()) }
            }
        }
        return RenderedLine(line, n)
    }
}

/**
 * The phone's copy of one PC terminal. The PC decides the size ([resize]) and, whenever it
 * changes, replays the whole terminal after a full reset, so nothing here has to reflow.
 */
class TerminalScreen(
    private val maxScrollback: Int = 1000,
    viewportCols: Int = 100,
    viewportRows: Int = 30
) {
    var renderedLines by mutableStateOf<List<RenderedLine>>(emptyList())
        private set
    var cols by mutableStateOf(viewportCols)
        private set
    var rows by mutableStateOf(viewportRows)
        private set

    /** Swipes should go to the running program instead of scrolling our history. */
    var programScrolls by mutableStateOf(false)
        private set

    private val scrollback = ArrayDeque<RenderedLine>()
    private var scrollbackLineOpen = false

    private var primary = blankScreen()
    private var alternate = blankScreen()
    private var isAlternate = false
    private val screen get() = if (isAlternate) alternate else primary

    private var row = 0
    private var col = 0
    private var savedRow = 0
    private var savedCol = 0
    private var top = 0
    private var bottom = viewportRows - 1
    private var style = CellStyle.Default
    private var cursorVisible = true
    private var autoWrap = true
    private var mouseModes = emptySet<Int>()
    private var sgrMouse = false
    private var lastChar = " "

    /** An escape sequence cut off at the end of the previous chunk. */
    private var pending = ""

    private fun blankScreen() = Array(rows) { Row(cols) }

    /** Erased cells keep the current background, as in xterm. */
    private val eraseStyle get() = if (style.bg == Color.Unspecified) CellStyle.Default else CellStyle(bg = style.bg)

    // ------------------------------------------------------------------ input

    @Synchronized
    fun feed(chunk: String) {
        val s = pending + chunk
        pending = ""
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\u001b') {
                val next = escape(s, i)
                if (next < 0) {
                    pending = s.substring(i)
                    break
                }
                i = next
            } else if (ch < ' ' || ch == '\u007f') {
                control(ch)
                i++
            } else {
                val cp = s.codePointAt(i)
                val n = Character.charCount(cp)
                put(s.substring(i, i + n), cp)
                i += n
            }
        }
        render()
    }

    private fun control(ch: Char) {
        when (ch) {
            '\r' -> col = 0
            '\n', '\u000b', '\u000c' -> lineFeed()
            '\b' -> col = max(0, min(col, cols - 1) - 1)
            '\t' -> col = min(cols - 1, (col / 8 + 1) * 8)
        }
    }

    private fun put(t: String, cp: Int) {
        val width = charWidth(cp)
        if (width == 0) {
            // Combining mark, joiner or variation selector: belongs to the previous character.
            var c = min(col, cols) - 1
            if (c > 0 && screen[row].text[c].isEmpty()) c--
            if (c >= 0) screen[row].text[c] += t
            return
        }
        if (col + width > cols) {
            if (autoWrap) {
                screen[row].wrapped = true
                col = 0
                lineFeed()
            } else {
                col = max(0, cols - width)
            }
        }
        screen[row].set(col, t, style)
        if (width == 2 && col + 1 < cols) {
            screen[row].set(col + 1, " ", style)
            screen[row].text[col + 1] = ""
        }
        col += width
        lastChar = t
    }

    /** Handles the sequence at [i]; returns the index after it, or -1 if it is incomplete. */
    private fun escape(s: String, i: Int): Int {
        if (i + 1 >= s.length) return -1
        when (s[i + 1]) {
            '[' -> {
                var j = i + 2
                while (j < s.length) {
                    val c = s[j]
                    // A new escape aborts the unfinished one.
                    if (c == '\u001b') return j
                    if (c in '@'..'~') {
                        csi(s.substring(i + 2, j), c)
                        return j + 1
                    }
                    j++
                }
                return -1
            }
            // OSC, DCS, SOS, PM, APC: titles, links, images. Skipped.
            ']', 'P', 'X', '^', '_' -> {
                var j = i + 2
                while (j < s.length) {
                    if (s[j] == '\u0007') return j + 1
                    if (s[j] == '\u001b') {
                        if (j + 1 >= s.length) return -1
                        return if (s[j + 1] == '\\') j + 2 else j
                    }
                    j++
                }
                return if (s.length - i > MAX_PENDING) s.length else -1
            }
            '(', ')', '*', '+', '#', '%', ' ' -> return if (i + 2 < s.length) i + 3 else -1
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'D' -> lineFeed()
            'E' -> { col = 0; lineFeed() }
            'M' -> if (row == top) scrollDown(top, 1) else row = max(0, row - 1)
            'c' -> reset()
            '\u001b' -> return i + 1
        }
        return i + 2
    }

    private fun csi(raw: String, cmd: Char) {
        val private = raw.firstOrNull()?.takeIf { it in "<=>?" }
        // Sequences with intermediates (cursor shape, soft reset...) don't affect the display.
        if (raw.any { it in ' '..'/' }) return
        if (cmd == 'm') {
            if (private == null) sgr(raw)
            return
        }
        val params = raw.dropWhile { it in "<=>?" }.split(';').map { it.toIntOrNull() ?: 0 }
        if (private == '?') {
            if (cmd == 'h' || cmd == 'l') params.forEach { privateMode(it, cmd == 'h') }
            return
        }
        if (private != null) return

        fun arg(i: Int) = params.getOrElse(i) { 0 }
        val n = max(1, arg(0))
        // Clamped here so a pending wrap doesn't leave the cursor past the edge.
        if (cmd != 'b') col = min(col, cols - 1)
        val line = screen[row]
        when (cmd) {
            'A' -> row = max(if (row >= top) top else 0, row - n)
            'B', 'e' -> row = min(if (row <= bottom) bottom else rows - 1, row + n)
            'C', 'a' -> col = min(cols - 1, col + n)
            'D' -> col = max(0, col - n)
            'E' -> { col = 0; row = min(rows - 1, row + n) }
            'F' -> { col = 0; row = max(0, row - n) }
            'G', '`' -> col = min(cols, n) - 1
            'd' -> row = min(rows, n) - 1
            'H', 'f' -> {
                row = min(rows, n) - 1
                col = min(cols, max(1, arg(1))) - 1
            }
            'J' -> when (arg(0)) {
                0 -> {
                    line.clear(col, cols, eraseStyle)
                    for (r in row + 1 until rows) screen[r].clear(0, cols, eraseStyle)
                }
                1 -> {
                    for (r in 0 until row) screen[r].clear(0, cols, eraseStyle)
                    line.clear(0, col + 1, eraseStyle)
                }
                2 -> screen.forEach { it.clear(0, cols, eraseStyle) }
                3 -> clearScrollback()
            }
            'K' -> when (arg(0)) {
                0 -> line.clear(col, cols, eraseStyle)
                1 -> line.clear(0, col + 1, eraseStyle)
                2 -> line.clear(0, cols, eraseStyle)
            }
            'X' -> line.clear(col, col + n, eraseStyle)
            '@' -> line.insert(col, n, eraseStyle)
            'P' -> line.delete(col, n, eraseStyle)
            'L' -> if (row in top..bottom) scrollDown(row, n)
            'M' -> if (row in top..bottom) scrollUp(row, n)
            'S' -> scrollUp(top, n)
            'T' -> scrollDown(top, n)
            'b' -> repeat(min(n, cols * rows)) { put(lastChar, lastChar.codePointAt(0)) }
            'r' -> {
                val t = n - 1
                val b = (if (arg(1) == 0) rows else min(rows, arg(1))) - 1
                if (t < b) {
                    top = t
                    bottom = b
                    row = 0
                    col = 0
                }
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
        }
    }

    private fun privateMode(mode: Int, on: Boolean) {
        when (mode) {
            7 -> autoWrap = on
            25 -> cursorVisible = on
            1000, 1002, 1003 -> mouseModes = if (on) mouseModes + mode else mouseModes - mode
            1006 -> sgrMouse = on
            47, 1047, 1049 -> {
                if (on == isAlternate) return
                if (on) {
                    if (mode == 1049) saveCursor()
                    alternate = blankScreen()
                }
                isAlternate = on
                top = 0
                bottom = rows - 1
                if (!on && mode == 1049) restoreCursor()
            }
        }
    }

    private fun saveCursor() {
        savedRow = row
        savedCol = col
    }

    private fun restoreCursor() {
        row = savedRow.coerceIn(0, rows - 1)
        col = savedCol.coerceIn(0, cols - 1)
    }

    // -------------------------------------------------------------- scrolling

    private fun lineFeed() {
        when {
            row == bottom -> scrollUp(top, 1)
            row < rows - 1 -> row++
        }
    }

    private fun scrollUp(from: Int, n: Int) {
        val s = screen
        repeat(min(n, bottom - from + 1)) {
            // Only lines leaving the top of the whole screen are history.
            if (from == 0 && !isAlternate) addToScrollback(s[0])
            for (r in from until bottom) s[r] = s[r + 1]
            s[bottom] = Row(cols).also { it.clear(0, cols, eraseStyle) }
        }
    }

    private fun scrollDown(from: Int, n: Int) {
        val s = screen
        repeat(min(n, bottom - from + 1)) {
            for (r in bottom downTo from + 1) s[r] = s[r - 1]
            s[from] = Row(cols).also { it.clear(0, cols, eraseStyle) }
        }
    }

    /** Rows the terminal wrapped are joined again, so history re-wraps to any width. */
    private fun addToScrollback(r: Row) {
        val line = r.render()
        val open = if (scrollbackLineOpen) scrollback.lastOrNull() else null
        if (open != null && open.cells < MAX_JOINED_CELLS) {
            scrollback[scrollback.size - 1] = RenderedLine(open.text + line.text, open.cells + line.cells)
        } else {
            scrollback.addLast(line)
            if (scrollback.size > maxScrollback) scrollback.removeFirst()
        }
        scrollbackLineOpen = r.wrapped
    }

    private fun clearScrollback() {
        scrollback.clear()
        scrollbackLineOpen = false
    }

    // ----------------------------------------------------------------- style

    private fun sgr(raw: String) {
        if (raw.isEmpty()) {
            style = CellStyle.Default
            return
        }
        val groups = raw.split(';')
        var i = 0
        while (i < groups.size) {
            val sub = groups[i].split(':').map { it.toIntOrNull() ?: 0 }
            when (val code = sub[0]) {
                0 -> style = CellStyle.Default
                1 -> style = style.copy(bold = true)
                2 -> style = style.copy(dim = true)
                3 -> style = style.copy(italic = true)
                4 -> style = style.copy(underline = sub.getOrElse(1) { 1 } != 0)
                7 -> style = style.copy(inverse = true)
                9 -> style = style.copy(strike = true)
                21 -> style = style.copy(underline = true)
                22 -> style = style.copy(bold = false, dim = false)
                23 -> style = style.copy(italic = false)
                24 -> style = style.copy(underline = false)
                27 -> style = style.copy(inverse = false)
                29 -> style = style.copy(strike = false)
                in 30..37 -> style = style.copy(fg = palette(code - 30))
                39 -> style = style.copy(fg = Color.Unspecified)
                in 40..47 -> style = style.copy(bg = palette(code - 40))
                49 -> style = style.copy(bg = Color.Unspecified)
                in 90..97 -> style = style.copy(fg = palette(code - 90 + 8))
                in 100..107 -> style = style.copy(bg = palette(code - 100 + 8))
                38, 48, 58 -> {
                    val color = if (sub.size > 1) {
                        extendedColor(sub.drop(1))
                    } else {
                        val rest = groups.drop(i + 1).map { it.toIntOrNull() ?: 0 }
                        i += when (rest.firstOrNull()) { 2 -> 4; 5 -> 2; else -> 0 }
                        extendedColor(rest.take(4))
                    }
                    if (color != null && code == 38) style = style.copy(fg = color)
                    if (color != null && code == 48) style = style.copy(bg = color)
                }
            }
            i++
        }
    }

    /** `5;n` or `2;r;g;b` (the colon form may carry a colour-space id before r). */
    private fun extendedColor(p: List<Int>): Color? = when {
        p.size >= 2 && p[0] == 5 -> palette(p[1])
        p.size >= 4 && p[0] == 2 -> {
            val (r, g, b) = p.takeLast(3).map { it.coerceIn(0, 255) }
            Color(r, g, b)
        }
        else -> null
    }

    // ---------------------------------------------------------------- output

    private fun render() {
        val s = screen
        val cursor = if (cursorVisible) row else -1
        var last = rows - 1
        while (last > row && s[last].isBlank()) last--
        val lines = ArrayList<RenderedLine>(scrollback.size + last + 1)
        if (!isAlternate) lines.addAll(scrollback)
        for (r in 0..last) lines.add(s[r].render(if (r == cursor) min(col, cols - 1) else -1))
        programScrolls = isAlternate || mouseModes.isNotEmpty()
        renderedLines = lines
    }

    @Synchronized
    fun getPlainText(): String {
        val sb = StringBuilder()
        if (!isAlternate) {
            scrollback.forEachIndexed { i, line ->
                sb.append(line.text.text.trimEnd())
                if (i < scrollback.size - 1 || !scrollbackLineOpen) sb.append('\n')
            }
        }
        for (r in screen) {
            sb.append(r.plain())
            if (!r.wrapped) sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** Keys that scroll the running program one step; null when our own history scrolls. */
    @Synchronized
    fun wheelInput(up: Boolean): String? = when {
        mouseModes.isNotEmpty() && sgrMouse -> "\u001b[<${if (up) 64 else 65};${cols / 2};${rows / 2}M"
        mouseModes.isNotEmpty() -> {
            val x = (32 + min(cols / 2, 90)).toChar()
            val y = (32 + min(rows / 2, 90)).toChar()
            "\u001b[M${if (up) '`' else 'a'}$x$y"
        }
        isAlternate -> (if (up) "\u001b[A" else "\u001b[B").repeat(3)
        else -> null
    }

    /** Adopts the PC's size. The PC replays the terminal right after. */
    @Synchronized
    fun resize(newCols: Int, newRows: Int) {
        cols = newCols.coerceIn(1, 1000)
        rows = newRows.coerceIn(1, 1000)
        reset()
    }

    @Synchronized
    fun clear() {
        reset()
        pending = ""
        renderedLines = emptyList()
    }

    private fun reset() {
        clearScrollback()
        primary = blankScreen()
        alternate = blankScreen()
        isAlternate = false
        row = 0
        col = 0
        savedRow = 0
        savedCol = 0
        top = 0
        bottom = rows - 1
        style = CellStyle.Default
        cursorVisible = true
        autoWrap = true
        mouseModes = emptySet()
        sgrMouse = false
    }

    private companion object {
        const val MAX_PENDING = 64 * 1024
        const val MAX_JOINED_CELLS = 4000

        val basePalette = longArrayOf(
            0xFF0F1218, 0xFFEF4444, 0xFF22C55E, 0xFFEAB308, 0xFF3B82F6, 0xFFA855F7, 0xFF06B6D4, 0xFFE2E8F0,
            0xFF64748B, 0xFFF87171, 0xFF4ADE80, 0xFFFACC15, 0xFF60A5FA, 0xFFC084FC, 0xFF22D3EE, 0xFFFFFFFF
        ).map { Color(it) }

        fun palette(n: Int): Color = when (n) {
            in 0..15 -> basePalette[n]
            in 16..231 -> {
                val v = n - 16
                fun level(x: Int) = if (x == 0) 0 else 55 + 40 * x
                Color(level(v / 36), level(v / 6 % 6), level(v % 6))
            }
            in 232..255 -> {
                val gray = (n - 232) * 10 + 8
                Color(gray, gray, gray)
            }
            else -> Color.Unspecified
        }

        /** Terminal columns taken by a character: 0, 1 or 2. */
        fun charWidth(cp: Int): Int {
            if (cp < 0x300) return if (cp in 0x80..0x9f || cp == 0xAD) 0 else 1
            when (Character.getType(cp).toByte()) {
                Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT -> return 0
            }
            val wide = cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF ||
                cp in 0x3400..0x4DBF || cp in 0x4E00..0xA4CF || cp in 0xA960..0xA97F ||
                cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE6F ||
                cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 ||
                cp in 0x1F300..0x1F64F || cp in 0x1F680..0x1F6FF || cp in 0x1F7E0..0x1F7EB ||
                cp in 0x1F900..0x1F9FF || cp in 0x1FA70..0x1FAFF || cp in 0x20000..0x3FFFD ||
                cp in wideSymbols
            return if (wide) 2 else 1
        }

        /** Symbols below the emoji blocks that Unicode marks as East Asian Wide. */
        val wideSymbols = setOf(
            0x231A, 0x231B, 0x23E9, 0x23EA, 0x23EB, 0x23EC, 0x23F0, 0x23F3, 0x25FD, 0x25FE, 0x2614, 0x2615,
            0x267F, 0x2693, 0x26A1, 0x26AA, 0x26AB, 0x26BD, 0x26BE, 0x26C4, 0x26C5, 0x26CE, 0x26D4, 0x26EA,
            0x26F2, 0x26F3, 0x26F5, 0x26FA, 0x26FD, 0x2705, 0x270A, 0x270B, 0x2728, 0x274C, 0x274E, 0x2753,
            0x2754, 0x2755, 0x2757, 0x2795, 0x2796, 0x2797, 0x27B0, 0x27BF, 0x2B1B, 0x2B1C, 0x2B50, 0x2B55
        ) + (0x2648..0x2653)
    }
}
