package com.omnilink.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardDoubleArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnilink.android.terminal.TerminalScreen
import kotlin.math.abs
import kotlinx.coroutines.delay

/** Terminal grid size, in characters. */
data class GridSize(val cols: Int, val rows: Int)

/** Used when "Fit phone width" is off: a desktop-like grid, panned sideways. */
private val DesktopGrid = GridSize(100, 30)

/**
 * Shows a terminal and works out how many characters fit, reported through [onGridSize].
 * Call it under `key(tab.id)`: scroll tracking belongs to one terminal.
 */
@Composable
fun TerminalView(
    screen: TerminalScreen,
    listState: LazyListState,
    fontSize: Float,
    fitWidth: Boolean,
    isFullScreen: Boolean,
    onGridSize: (GridSize) -> Unit,
    onFitToPhone: () -> Unit,
    onInput: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val style = TextStyle(
            color = Omni.TermText,
            fontFamily = FontFamily.Monospace,
            fontSize = fontSize.sp,
            lineHeight = (fontSize * 1.35f).sp
        )
        val sample = remember(style, density) { measurer.measure("M".repeat(20), style, softWrap = false) }
        val charWidth = (sample.size.width / 20f).coerceAtLeast(1f)
        val rowHeight = sample.size.height.coerceAtLeast(1).toFloat()

        // Size the grid as if the keyboard were closed. Otherwise every time it opens, the
        // PC program would be resized and redraw itself.
        val barsBottom = if (isFullScreen) 0 else WindowInsets.systemBars.union(WindowInsets.displayCutout).getBottom(density)
        val keyboard = (WindowInsets.ime.getBottom(density) - barsBottom).coerceAtLeast(0)
        val padX = 6.dp
        val padY = 8.dp
        val usableW = constraints.maxWidth - with(density) { (padX * 2).toPx() }
        val usableH = constraints.maxHeight + keyboard - with(density) { (padY * 2).toPx() }
        val fitRows = (usableH / rowHeight).toInt().coerceIn(8, 200)
        // While the keyboard slides, its inset and our height can be a frame apart.
        val closedRows = remember(rowHeight, constraints.maxWidth) { intArrayOf(0) }
        if (keyboard == 0 || closedRows[0] == 0) closedRows[0] = fitRows
        val grid = if (fitWidth) {
            GridSize((usableW / charWidth).toInt().coerceIn(20, 300), closedRows[0])
        } else {
            DesktopGrid
        }
        LaunchedEffect(grid) {
            delay(250)
            onGridSize(grid)
        }

        val lines = screen.renderedLines

        // Stay at the newest line until the user scrolls up; resume when they return.
        var follow by remember { mutableStateOf(true) }
        var dragged by remember { mutableStateOf(false) }
        LaunchedEffect(listState) {
            listState.interactionSource.interactions.collect {
                if (it is DragInteraction.Start) {
                    dragged = true
                    follow = false
                }
            }
        }
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
                if (!scrolling && dragged && !listState.canScrollForward) {
                    follow = true
                    dragged = false
                }
            }
        }
        LaunchedEffect(screen.programScrolls) { if (screen.programScrolls) follow = true }
        LaunchedEffect(lines, constraints.maxHeight, follow) {
            if (follow && lines.isNotEmpty()) listState.scrollToItem(lines.size - 1)
        }

        val swipe = if (screen.programScrolls) {
            Modifier.pointerInput(screen, rowHeight) {
                var travel = 0f
                val step = rowHeight * 3
                detectVerticalDragGestures(onDragStart = { travel = 0f }) { change, dy ->
                    change.consume()
                    travel += dy
                    while (abs(travel) >= step) {
                        val up = travel > 0
                        travel -= if (up) step else -step
                        screen.wheelInput(up)?.let(onInput)
                    }
                }
            }
        } else {
            Modifier
        }
        val pan = if (fitWidth) Modifier else Modifier.horizontalScroll(rememberScrollState())

        SelectionContainer(Modifier.fillMaxSize().then(swipe)) {
            LazyColumn(
                state = listState,
                userScrollEnabled = !screen.programScrolls,
                modifier = Modifier
                    .fillMaxSize()
                    .then(pan)
                    .padding(horizontal = padX, vertical = padY)
            ) {
                items(count = lines.size, key = { it }) { index ->
                    lines.getOrNull(index)?.let { line ->
                        Text(
                            text = line.text,
                            style = style,
                            // Lines made for this width never wrap: symbols from fallback fonts
                            // can be a little wider than one cell and would spill over.
                            softWrap = fitWidth && line.cells > grid.cols,
                            overflow = TextOverflow.Clip
                        )
                    }
                }
            }
        }

        // The PC window resized this terminal for itself.
        var sizedForPc by remember { mutableStateOf(false) }
        val mismatch = screen.cols != grid.cols || screen.rows != grid.rows
        LaunchedEffect(mismatch) {
            if (mismatch) delay(1500)
            sizedForPc = mismatch
        }
        Column(
            modifier = Modifier.align(Alignment.BottomEnd).padding(10.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!follow && !screen.programScrolls) {
                FloatingChip(onClick = { follow = true; dragged = false }) {
                    Icon(
                        Icons.Default.KeyboardDoubleArrowDown,
                        contentDescription = "Jump to latest output",
                        tint = Omni.Accent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (sizedForPc) {
                FloatingChip(onClick = onFitToPhone) {
                    Text("Sized for PC · Fit to phone", color = Omni.Accent, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun FloatingChip(onClick: () -> Unit, content: @Composable () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = Omni.CardHi,
        border = BorderStroke(1.dp, Omni.BorderHi)
    ) {
        Box(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) { content() }
    }
}
