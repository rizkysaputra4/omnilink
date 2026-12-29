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
import kotlin.math.max
import kotlin.math.min

data class StyledChar(
    val text: String = " ",
    val color: Color = Color(0xFFD4D9E2),
    val bgColor: Color = Color.Transparent,
    val isBold: Boolean = false,
    val isDim: Boolean = false,
    val isUnderline: Boolean = false,
    val isInverse: Boolean = false
)

class TerminalRow(val maxCols: Int = 100) {
    private val chars = ArrayList<StyledChar>()

    @Synchronized
    fun setChar(col: Int, sc: StyledChar) {
        if (col < 0 || col >= maxCols) return
        while (chars.size <= col) {
            chars.add(StyledChar(" ", sc.color, sc.bgColor))
        }
        chars[col] = sc
    }

    @Synchronized
    fun clearToEnd(fromCol: Int) {
        val toKeep = max(0, fromCol)
        while (chars.size > toKeep) {
            chars.removeAt(chars.size - 1)
        }
    }

    @Synchronized
    fun clearFromStart(toCol: Int) {
        val end = min(chars.size, toCol + 1)
        for (i in 0 until end) {
            chars[i] = StyledChar(" ", Color(0xFFD4D9E2), Color.Transparent)
        }
    }

    @Synchronized
    fun clearAll() {
        chars.clear()
    }

    @Synchronized
    fun isEmpty(): Boolean {
        if (chars.isEmpty()) return true
        val snapshot = ArrayList(chars)
        return snapshot.all { it.text == " " || it.text.isEmpty() }
    }

    @Synchronized
    fun toPlainText(): String {
        if (chars.isEmpty()) return ""
        val snapshot = ArrayList(chars)
        var lastNonSpace = snapshot.size - 1
        while (lastNonSpace >= 0 && (snapshot[lastNonSpace].text == " " || snapshot[lastNonSpace].text.isEmpty())) {
            lastNonSpace--
        }
        if (lastNonSpace < 0) return ""
        val sb = StringBuilder(lastNonSpace + 1)
        for (i in 0..lastNonSpace) {
            sb.append(snapshot[i].text)
        }
        return sb.toString()
    }

    @Synchronized
    fun toAnnotatedString(defaultColor: Color): AnnotatedString {
        if (chars.isEmpty()) return AnnotatedString("")
        val snapshot = ArrayList(chars)

        var lastNonSpace = snapshot.size - 1
        while (lastNonSpace >= 0 && (snapshot[lastNonSpace].text == " " || snapshot[lastNonSpace].text.isEmpty()) && snapshot[lastNonSpace].bgColor == Color.Transparent) {
            lastNonSpace--
        }
        if (lastNonSpace < 0) return AnnotatedString("")

        return buildAnnotatedString {
            var i = 0
            while (i <= lastNonSpace) {
                val sc = snapshot[i]
                val start = length

                var fg = sc.color
                var bg = sc.bgColor
                if (sc.isInverse) {
                    val tmp = fg
                    fg = if (bg != Color.Transparent) bg else Color(0xFF08090D)
                    bg = tmp
                }
                if (sc.isDim) {
                    fg = fg.copy(alpha = 0.6f)
                }

                val curFg = fg
                val curBg = bg
                val curBold = sc.isBold
                val curUnderline = sc.isUnderline

                while (i <= lastNonSpace) {
                    val nextSc = snapshot[i]
                    var nFg = nextSc.color
                    var nBg = nextSc.bgColor
                    if (nextSc.isInverse) {
                        val tmp = nFg
                        nFg = if (nBg != Color.Transparent) nBg else Color(0xFF08090D)
                        nBg = tmp
                    }
                    if (nextSc.isDim) {
                        nFg = nFg.copy(alpha = 0.6f)
                    }

                    if (nFg != curFg || nBg != curBg || nextSc.isBold != curBold || nextSc.isUnderline != curUnderline) {
                        break
                    }
                    append(nextSc.text)
                    i++
                }

                val end = length
                addStyle(
                    SpanStyle(
                        color = curFg,
                        background = if (curBg != Color.Transparent) curBg else Color.Unspecified,
                        fontWeight = if (curBold) FontWeight.Bold else FontWeight.Normal,
                        textDecoration = if (curUnderline) TextDecoration.Underline else TextDecoration.None
                    ),
                    start,
                    end
                )
            }
        }
    }
}

class TerminalScreen(
    val maxScrollback: Int = 1000,
    var viewportRows: Int = 30,
    var viewportCols: Int = 100,
    val defaultColor: Color = Color(0xFFD4D9E2)
) {
    var renderedLines by mutableStateOf<List<AnnotatedString>>(emptyList())
        private set

    var isAlternateScreen by mutableStateOf(false)
        private set

    private val scrollback = ArrayList<AnnotatedString>()
    private val scrollbackPlain = ArrayList<String>()

    private var primaryViewport = Array(viewportRows) { TerminalRow(viewportCols) }
    private var alternateViewport = Array(viewportRows) { TerminalRow(viewportCols) }
    private val pendingBuffer = StringBuilder()

    private var cursorRow = 0
    private var cursorCol = 0
    private var savedCursorRow = 0
    private var savedCursorCol = 0

    private var currentColor = defaultColor
    private var currentBgColor = Color.Transparent
    private var isBold = false
    private var isDim = false
    private var isUnderline = false
    private var isInverse = false
    var isCursorVisible = true
        private set

    private val ansiColorMap = mapOf(
        0 to Color(0xFF0F1218),  // Black
        1 to Color(0xFFEF4444),  // Red
        2 to Color(0xFF22C55E),  // Green
        3 to Color(0xFFEAB308),  // Yellow
        4 to Color(0xFF3B82F6),  // Blue
        5 to Color(0xFFA855F7),  // Magenta
        6 to Color(0xFF06B6D4),  // Cyan
        7 to Color(0xFFE2E8F0),  // White

        // Bright variants (90-97)
        8 to Color(0xFF64748B),  // Bright Black / Gray
        9 to Color(0xFFF87171),  // Bright Red
        10 to Color(0xFF4ADE80), // Bright Green
        11 to Color(0xFFFACC15), // Bright Yellow
        12 to Color(0xFF60A5FA), // Bright Blue
        13 to Color(0xFFC084FC), // Bright Magenta
        14 to Color(0xFF22D3EE), // Bright Cyan
        15 to Color(0xFFFFFFFF)  // Bright White
    )

    private fun getActiveViewport(): Array<TerminalRow> {
        return if (isAlternateScreen) alternateViewport else primaryViewport
    }

    private fun lineFeed() {
        val vp = getActiveViewport()
        val maxR = vp.size - 1
        if (maxR < 0) return
        cursorRow = cursorRow.coerceIn(0, maxR)

        if (cursorRow < maxR) {
            cursorRow++
        } else {
            // Scroll viewport up by 1 line
            if (!isAlternateScreen) {
                val topRow = vp[0]
                val topRowStr = topRow.toAnnotatedString(defaultColor)
                val topRowPlain = topRow.toPlainText()
                scrollback.add(topRowStr)
                scrollbackPlain.add(topRowPlain)
                while (scrollback.size > maxScrollback) {
                    scrollback.removeAt(0)
                    scrollbackPlain.removeAt(0)
                }
            }
            for (r in 0 until maxR) {
                vp[r] = vp[r + 1]
            }
            vp[maxR] = TerminalRow(viewportCols)
        }
    }

    private fun putChar(str: String) {
        val vp = getActiveViewport()
        val maxR = vp.size - 1
        if (maxR < 0) return
        if (cursorCol >= viewportCols) {
            cursorCol = 0
            lineFeed()
        }
        val safeRow = cursorRow.coerceIn(0, maxR)
        vp[safeRow].setChar(
            cursorCol,
            StyledChar(
                text = str,
                color = currentColor,
                bgColor = currentBgColor,
                isBold = isBold,
                isDim = isDim,
                isUnderline = isUnderline,
                isInverse = isInverse
            )
        )
        cursorCol++
    }

    @Synchronized
    fun feed(rawText: String) {
        val text = if (pendingBuffer.isNotEmpty()) {
            val combined = pendingBuffer.toString() + rawText
            pendingBuffer.clear()
            combined
        } else {
            rawText
        }

        var idx = 0
        val len = text.length

        while (idx < len) {
            val ch = text[idx]

            when {
                ch == '\u001b' -> {
                    val escapeStart = idx
                    idx++
                    if (idx >= len) {
                        pendingBuffer.append(text.substring(escapeStart))
                        break
                    }
                    val next = text[idx]
                    when (next) {
                        '[' -> {
                            idx++
                            val sb = StringBuilder()
                            var foundTerminator = false
                            while (idx < len) {
                                val c = text[idx]
                                if (c in '@'..'~') {
                                    handleCsi(sb.toString(), c)
                                    idx++
                                    foundTerminator = true
                                    break
                                } else {
                                    sb.append(c)
                                    idx++
                                }
                            }
                            if (!foundTerminator) {
                                pendingBuffer.append(text.substring(escapeStart))
                                break
                            }
                        }
                        ']' -> {
                            // OSC sequence: skip until BEL (\u0007) or ST (\u001b\)
                            idx++
                            var foundEnd = false
                            while (idx < len) {
                                if (text[idx] == '\u0007') {
                                    idx++
                                    foundEnd = true
                                    break
                                } else if (text[idx] == '\u001b' && idx + 1 < len && text[idx + 1] == '\\') {
                                    idx += 2
                                    foundEnd = true
                                    break
                                }
                                idx++
                            }
                            if (!foundEnd) {
                                pendingBuffer.append(text.substring(escapeStart))
                                break
                            }
                        }
                        '7' -> { // DEC save cursor
                            savedCursorRow = cursorRow
                            savedCursorCol = cursorCol
                            idx++
                        }
                        '8' -> { // DEC restore cursor
                            cursorRow = savedCursorRow.coerceIn(0, viewportRows - 1)
                            cursorCol = savedCursorCol.coerceIn(0, viewportCols - 1)
                            idx++
                        }
                        '(', ')', '*', '+' -> {
                            if (idx + 1 < len) {
                                idx += 2
                            } else {
                                pendingBuffer.append(text.substring(escapeStart))
                                break
                            }
                        }
                        else -> {
                            idx++
                        }
                    }
                }
                ch == '\r' -> {
                    cursorCol = 0
                    idx++
                }
                ch == '\n' -> {
                    lineFeed()
                    idx++
                }
                ch == '\b' -> {
                    cursorCol = max(0, cursorCol - 1)
                    idx++
                }
                ch == '\t' -> {
                    val nextTab = (cursorCol / 8 + 1) * 8
                    cursorCol = min(viewportCols - 1, nextTab)
                    idx++
                }
                ch < ' ' -> {
                    // Other control chars
                    idx++
                }
                else -> {
                    // Support UTF-16 surrogate pairs (emojis, etc.)
                    val codePoint = text.codePointAt(idx)
                    val charCount = Character.charCount(codePoint)
                    val str = text.substring(idx, idx + charCount)
                    putChar(str)
                    idx += charCount
                }
            }
        }

        rebuildRenderedLines()
    }

    private fun handleCsi(params: String, cmd: Char) {
        val vp = getActiveViewport()

        // Handle private modes (\x1b[?...h and \x1b[?...l)
        if (params.startsWith("?")) {
            val mode = params.substring(1).toIntOrNull() ?: 0
            when (cmd) {
                'h' -> {
                    when (mode) {
                        1049, 47 -> { // Alternate screen buffer ON
                            isAlternateScreen = true
                            alternateViewport.forEach { it.clearAll() }
                            cursorRow = 0
                            cursorCol = 0
                        }
                        25 -> { // Show cursor
                            isCursorVisible = true
                        }
                    }
                }
                'l' -> {
                    when (mode) {
                        1049, 47 -> { // Alternate screen buffer OFF
                            isAlternateScreen = false
                        }
                        25 -> { // Hide cursor
                            isCursorVisible = false
                        }
                    }
                }
            }
            return
        }

        val maxR = (vp.size - 1).coerceAtLeast(0)
        val maxC = (viewportCols - 1).coerceAtLeast(0)
        cursorRow = cursorRow.coerceIn(0, maxR)
        cursorCol = cursorCol.coerceIn(0, maxC)

        when (cmd) {
            'm' -> {
                handleSgr(params)
            }
            'H', 'f' -> {
                val parts = params.split(';').mapNotNull { it.toIntOrNull() }
                val targetRow = if (parts.isNotEmpty()) parts[0] - 1 else 0
                val targetCol = if (parts.size > 1) parts[1] - 1 else 0
                cursorRow = targetRow.coerceIn(0, maxR)
                cursorCol = targetCol.coerceIn(0, maxC)
            }
            'A' -> {
                val n = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                cursorRow = (cursorRow - n).coerceIn(0, maxR)
            }
            'B' -> {
                val n = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                cursorRow = (cursorRow + n).coerceIn(0, maxR)
            }
            'C' -> {
                val n = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                cursorCol = (cursorCol + n).coerceIn(0, maxC)
            }
            'D' -> {
                val n = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                cursorCol = (cursorCol - n).coerceIn(0, maxC)
            }
            'G' -> {
                val col = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                cursorCol = (col - 1).coerceIn(0, maxC)
            }
            'd' -> {
                val row = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                cursorRow = (row - 1).coerceIn(0, maxR)
            }
            'J' -> {
                val p = params.filter { it.isDigit() }.toIntOrNull() ?: 0
                when (p) {
                    0 -> {
                        vp[cursorRow].clearToEnd(cursorCol)
                        for (r in (cursorRow + 1)..maxR) {
                            vp[r].clearAll()
                        }
                    }
                    1 -> {
                        for (r in 0 until cursorRow) {
                            vp[r].clearAll()
                        }
                        vp[cursorRow].clearFromStart(cursorCol)
                    }
                    2 -> {
                        for (r in 0..maxR) {
                            vp[r].clearAll()
                        }
                        cursorRow = 0
                        cursorCol = 0
                    }
                    3 -> {
                        scrollback.clear()
                        scrollbackPlain.clear()
                    }
                }
            }
            'K' -> {
                val p = params.filter { it.isDigit() }.toIntOrNull() ?: 0
                when (p) {
                    0 -> vp[cursorRow].clearToEnd(cursorCol)
                    1 -> vp[cursorRow].clearFromStart(cursorCol)
                    2 -> vp[cursorRow].clearAll()
                }
            }
            'X' -> {
                val n = params.filter { it.isDigit() }.toIntOrNull() ?: 1
                for (i in 0 until n) {
                    if (cursorCol + i <= maxC) {
                        vp[cursorRow].setChar(cursorCol + i, StyledChar(" ", currentColor, currentBgColor))
                    }
                }
            }
            'M' -> {
                val n = (params.filter { it.isDigit() }.toIntOrNull() ?: 1).coerceIn(1, (maxR - cursorRow + 1).coerceAtLeast(1))
                for (r in cursorRow until (maxR - n + 1)) {
                    if (r + n <= maxR) {
                        vp[r] = vp[r + n]
                    }
                }
                for (r in (maxR - n + 1)..maxR) {
                    if (r in 0..maxR) {
                        vp[r] = TerminalRow(viewportCols)
                    }
                }
            }
            'L' -> {
                val n = (params.filter { it.isDigit() }.toIntOrNull() ?: 1).coerceIn(1, (maxR - cursorRow + 1).coerceAtLeast(1))
                for (r in maxR downTo (cursorRow + n)) {
                    if (r - n in 0..maxR) {
                        vp[r] = vp[r - n]
                    }
                }
                for (r in cursorRow until min(cursorRow + n, maxR + 1)) {
                    if (r in 0..maxR) {
                        vp[r] = TerminalRow(viewportCols)
                    }
                }
            }
            's' -> { // ANSI save cursor
                savedCursorRow = cursorRow
                savedCursorCol = cursorCol
            }
            'u' -> { // ANSI restore cursor
                cursorRow = savedCursorRow.coerceIn(0, maxR)
                cursorCol = savedCursorCol.coerceIn(0, maxC)
            }
            else -> {}
        }
    }

    private fun handleSgr(params: String) {
        if (params.isEmpty()) {
            resetSgr()
            return
        }

        val tokens = params.split(';').mapNotNull { it.toIntOrNull() }
        var i = 0
        while (i < tokens.size) {
            when (val code = tokens[i]) {
                0 -> resetSgr()
                1 -> isBold = true
                2 -> isDim = true
                4 -> isUnderline = true
                7 -> isInverse = true
                22 -> {
                    isBold = false
                    isDim = false
                }
                24 -> isUnderline = false
                27 -> isInverse = false
                in 30..37 -> {
                    currentColor = ansiColorMap[code - 30] ?: defaultColor
                }
                39 -> currentColor = defaultColor
                in 40..47 -> {
                    currentBgColor = ansiColorMap[code - 40] ?: Color.Transparent
                }
                49 -> currentBgColor = Color.Transparent
                in 90..97 -> {
                    currentColor = ansiColorMap[code - 90 + 8] ?: defaultColor
                }
                in 100..107 -> {
                    currentBgColor = ansiColorMap[code - 100 + 8] ?: Color.Transparent
                }
                38 -> { // Foreground 256 or RGB
                    if (i + 1 < tokens.size) {
                        when (tokens[i + 1]) {
                            2 -> {
                                if (i + 4 < tokens.size) {
                                    val r = tokens[i + 2].coerceIn(0, 255)
                                    val g = tokens[i + 3].coerceIn(0, 255)
                                    val b = tokens[i + 4].coerceIn(0, 255)
                                    currentColor = Color(r, g, b)
                                    i += 4
                                }
                            }
                            5 -> {
                                if (i + 2 < tokens.size) {
                                    val n = tokens[i + 2]
                                    currentColor = ansi256Color(n)
                                    i += 2
                                }
                            }
                        }
                    }
                }
                48 -> { // Background 256 or RGB
                    if (i + 1 < tokens.size) {
                        when (tokens[i + 1]) {
                            2 -> {
                                if (i + 4 < tokens.size) {
                                    val r = tokens[i + 2].coerceIn(0, 255)
                                    val g = tokens[i + 3].coerceIn(0, 255)
                                    val b = tokens[i + 4].coerceIn(0, 255)
                                    currentBgColor = Color(r, g, b)
                                    i += 4
                                }
                            }
                            5 -> {
                                if (i + 2 < tokens.size) {
                                    val n = tokens[i + 2]
                                    currentBgColor = ansi256Color(n)
                                    i += 2
                                }
                            }
                        }
                    }
                }
            }
            i++
        }
    }

    private fun resetSgr() {
        currentColor = defaultColor
        currentBgColor = Color.Transparent
        isBold = false
        isDim = false
        isUnderline = false
        isInverse = false
    }

    private fun ansi256Color(n: Int): Color {
        return when {
            n in 0..7 -> ansiColorMap[n] ?: defaultColor
            n in 8..15 -> ansiColorMap[n] ?: defaultColor
            n in 16..231 -> {
                val num = n - 16
                val b = (num % 6) * 51
                val g = ((num / 6) % 6) * 51
                val r = (num / 36) * 51
                Color(r, g, b)
            }
            n in 232..255 -> {
                val gray = (n - 232) * 10 + 8
                Color(gray, gray, gray)
            }
            else -> defaultColor
        }
    }

    @Synchronized
    private fun rebuildRenderedLines() {
        val vp = getActiveViewport()
        val maxR = vp.size - 1
        if (maxR < 0) {
            renderedLines = emptyList()
            return
        }

        cursorRow = cursorRow.coerceIn(0, maxR)
        cursorCol = cursorCol.coerceIn(0, (viewportCols - 1).coerceAtLeast(0))

        if (isAlternateScreen) {
            // When running interactive full-screen agents (Claude, AGY, htop),
            // render ONLY the active viewport without duplicating into scrollback!
            var lastNonEmpty = maxR
            while (lastNonEmpty > 0 && vp[lastNonEmpty].isEmpty()) {
                lastNonEmpty--
            }
            val rowsToInclude = max(cursorRow, lastNonEmpty).coerceIn(0, maxR)
            val result = ArrayList<AnnotatedString>(rowsToInclude + 1)
            for (r in 0..rowsToInclude) {
                result.add(vp[r].toAnnotatedString(defaultColor))
            }
            renderedLines = result
        } else {
            // Standard shell mode: scrollback + active viewport
            val result = ArrayList<AnnotatedString>(scrollback.size + maxR + 1)
            result.addAll(scrollback)
            var lastNonEmpty = maxR
            while (lastNonEmpty > 0 && vp[lastNonEmpty].isEmpty()) {
                lastNonEmpty--
            }
            val rowsToInclude = max(cursorRow, lastNonEmpty).coerceIn(0, maxR)
            for (r in 0..rowsToInclude) {
                result.add(vp[r].toAnnotatedString(defaultColor))
            }
            renderedLines = result
        }
    }

    @Synchronized
    fun getPlainText(): String {
        val vp = getActiveViewport()
        val maxR = vp.size - 1
        if (maxR < 0) return ""
        val sb = StringBuilder()
        if (!isAlternateScreen) {
            for (line in scrollbackPlain) {
                if (line.isNotEmpty()) {
                    sb.append(line).append('\n')
                }
            }
        }
        var lastNonEmpty = maxR
        while (lastNonEmpty > 0 && vp[lastNonEmpty].isEmpty()) {
            lastNonEmpty--
        }
        val rowsToInclude = max(cursorRow, lastNonEmpty).coerceIn(0, maxR)
        for (r in 0..rowsToInclude) {
            sb.append(vp[r].toPlainText()).append('\n')
        }
        return sb.toString().trimEnd()
    }

    @Synchronized
    fun resize(newCols: Int, newRows: Int) {
        val clampedCols = newCols.coerceIn(20, 250)
        val clampedRows = newRows.coerceIn(10, 100)
        if (clampedCols == viewportCols && clampedRows == viewportRows) return

        val oldCols = viewportCols
        val oldRows = viewportRows
        viewportCols = clampedCols
        viewportRows = clampedRows

        val newPrimary = Array(clampedRows) { r ->
            val row = TerminalRow(clampedCols)
            if (r < oldRows && r < primaryViewport.size) {
                val oldRow = primaryViewport[r]
                val plain = oldRow.toPlainText()
                for (c in 0 until min(plain.length, clampedCols)) {
                    row.setChar(c, StyledChar(plain[c].toString()))
                }
            }
            row
        }

        val newAlternate = Array(clampedRows) {
            TerminalRow(clampedCols)
        }

        primaryViewport = newPrimary
        alternateViewport = newAlternate
        cursorRow = cursorRow.coerceIn(0, clampedRows - 1)
        cursorCol = cursorCol.coerceIn(0, clampedCols - 1)
        rebuildRenderedLines()
    }

    @Synchronized
    fun clear() {
        pendingBuffer.clear()
        scrollback.clear()
        scrollbackPlain.clear()
        for (r in 0 until primaryViewport.size) {
            primaryViewport[r].clearAll()
        }
        for (r in 0 until alternateViewport.size) {
            alternateViewport[r].clearAll()
        }
        isAlternateScreen = false
        cursorRow = 0
        cursorCol = 0
        renderedLines = emptyList()
    }
}
