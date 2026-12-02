package app.ptgallery.ui.gallery

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** How long the handle stays after scrolling stops. */
private const val LINGER_MS = 1_500L

/** Shorter lists are quicker to flick through than to drag. */
private const val SCREENS_WORTH_A_HANDLE = 3

private val HANDLE_WIDTH = 48.dp
private val HANDLE_HEIGHT = 56.dp

/**
 * A handle at the right edge, as in Google Photos: it appears while the grid scrolls, can be
 * dragged to move through the whole library, and shows where you are while dragged.
 *
 * @param label names the place of the grid item at an index, such as its month.
 */
@Composable
fun FastScroller(state: LazyGridState, label: (Int) -> String?, modifier: Modifier = Modifier) {
    /** The last first-item position the grid can be scrolled to, or 0 if it's too short. */
    val range by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            val visible = info.visibleItemsInfo.size
            if (visible == 0 || info.totalItemsCount < visible * SCREENS_WORTH_A_HANDLE) 0 else info.totalItemsCount - visible
        }
    }
    if (range <= 0) return
    var dragged by remember { mutableStateOf<Float?>(null) }
    var shown by remember { mutableStateOf(false) }
    val busy = state.isScrollInProgress || dragged != null
    LaunchedEffect(busy) {
        if (busy) {
            shown = true
        } else {
            delay(LINGER_MS)
            shown = false
        }
    }
    val position by remember(state) {
        derivedStateOf {
            when {
                !state.canScrollForward -> 1f
                else -> (state.firstVisibleItemIndex.toFloat() / range).coerceIn(0f, 1f)
            }
        }
    }
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val travel = with(density) { (maxHeight - HANDLE_HEIGHT).toPx() }.coerceAtLeast(1f)
        val fraction = dragged ?: position
        val currentRange by rememberUpdatedState(range)
        val currentPosition by rememberUpdatedState(position)
        val currentTravel by rememberUpdatedState(travel)
        AnimatedVisibility(
            shown, Modifier.align(AbsoluteAlignment.TopRight).offset { IntOffset(0, (fraction * travel).roundToInt()) },
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (dragged != null) {
                    val index = (fraction * range).roundToInt()
                    label(index)?.let { text ->
                        Surface(
                            shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.inverseSurface,
                            shadowElevation = 4.dp,
                        ) {
                            Text(
                                text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("fast-scroll-label"),
                                style = MaterialTheme.typography.titleSmall, maxLines = 1,
                            )
                        }
                    }
                }
                Box(
                    Modifier
                        .size(HANDLE_WIDTH, HANDLE_HEIGHT)
                        // Keeps Android's back gesture from taking touches that start on the handle.
                        .systemGestureExclusion()
                        .pointerInput(state) {
                            detectVerticalDragGestures(
                                onDragStart = { dragged = currentPosition },
                                onDragEnd = { dragged = null },
                                onDragCancel = { dragged = null },
                            ) { change, amount ->
                                change.consume()
                                val next = ((dragged ?: currentPosition) + amount / currentTravel).coerceIn(0f, 1f)
                                dragged = next
                                state.requestScrollToItem((next * currentRange).roundToInt())
                            }
                        }
                        .testTag("fast-scroll")
                        .semantics { contentDescription = "Fast scroll handle" },
                    contentAlignment = AbsoluteAlignment.CenterRight,
                ) {
                    Surface(
                        Modifier.width(32.dp),
                        shape = RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest, shadowElevation = 4.dp,
                    ) {
                        Icon(Icons.Default.UnfoldMore, contentDescription = null, Modifier.padding(vertical = 12.dp, horizontal = 4.dp))
                    }
                }
            }
        }
    }
}
