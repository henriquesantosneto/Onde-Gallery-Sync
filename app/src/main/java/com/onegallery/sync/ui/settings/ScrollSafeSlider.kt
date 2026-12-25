package com.onegallery.sync.ui.settings

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Barra de ajuste dos Ajustes. A rolagem vertical da tela não muda o valor.
 * Toque na barra e arrasto horizontal da bolinha mudam o valor.
 */
@Composable
internal fun ScrollSafeSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    scrollInProgress: Boolean,
    modifier: Modifier = Modifier,
) {
    val latestValue by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestScroll by rememberUpdatedState(scrollInProgress)
    val latestRange by rememberUpdatedState(valueRange)
    Box(modifier.fillMaxWidth()) {
        Slider(
            value = latestValue,
            onValueChange = {},
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            Modifier
                .matchParentSize()
                .pointerInput(steps) {
                    val slop = viewConfiguration.touchSlop
                    val thumbRadius = 24.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (latestScroll) return@awaitEachGesture
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        val range = latestRange
                        val startedOnThumb = sliderThumbHit(
                            x = down.position.x,
                            width = width,
                            value = latestValue,
                            valueRange = range,
                            thumbRadius = thumbRadius,
                        )
                        var horizontal = false
                        var vertical = false
                        val start = down.position
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val dx = change.position.x - start.x
                            val dy = change.position.y - start.y
                            when (
                                sliderGestureIntent(
                                    dx = dx,
                                    dy = dy,
                                    slop = slop,
                                    horizontalAlready = horizontal,
                                    verticalAlready = vertical,
                                    startedOnThumb = startedOnThumb,
                                )
                            ) {
                                SliderGestureIntent.SCROLL -> vertical = true
                                SliderGestureIntent.ADJUST -> horizontal = true
                                SliderGestureIntent.WAIT -> Unit
                            }
                            if (vertical) {
                                if (!change.pressed) break
                                continue
                            }
                            if (startedOnThumb && abs(dx) >= abs(dy)) {
                                change.consume()
                            }
                            if (horizontal) {
                                change.consume()
                                latestOnChange(sliderValueAt(change.position.x, width, range, steps))
                            }
                            if (!change.pressed) {
                                if (horizontal) {
                                    latestOnFinished()
                                } else if (!vertical && abs(dx) <= slop && abs(dy) <= slop) {
                                    latestOnChange(sliderValueAt(change.position.x, width, range, steps))
                                    latestOnFinished()
                                }
                                break
                            }
                        }
                    }
                },
        )
    }
}

internal enum class SliderGestureIntent { WAIT, ADJUST, SCROLL }

internal fun sliderGestureIntent(
    dx: Float,
    dy: Float,
    slop: Float,
    horizontalAlready: Boolean,
    verticalAlready: Boolean,
    startedOnThumb: Boolean = false,
): SliderGestureIntent {
    if (verticalAlready) return SliderGestureIntent.SCROLL
    if (horizontalAlready) return SliderGestureIntent.ADJUST
    val ax = abs(dx)
    val ay = abs(dy)
    if (startedOnThumb) {
        if (ay > slop && ax < slop) return SliderGestureIntent.SCROLL
        if (ax > slop / 2f && ax >= ay) return SliderGestureIntent.ADJUST
        return SliderGestureIntent.WAIT
    }
    if (ay > slop && ay > ax) return SliderGestureIntent.SCROLL
    if (ax > slop && ax >= ay) return SliderGestureIntent.ADJUST
    return SliderGestureIntent.WAIT
}

internal fun sliderThumbHit(
    x: Float,
    width: Float,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    thumbRadius: Float,
): Boolean {
    val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 0f } ?: return false
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val thumbX = fraction * width.coerceAtLeast(1f)
    return abs(x - thumbX) <= thumbRadius
}

internal fun sliderValueAt(
    x: Float,
    width: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
): Float {
    val fraction = (x / width.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val raw = valueRange.start + fraction * (valueRange.endInclusive - valueRange.start)
    if (steps <= 0) return raw.coerceIn(valueRange.start, valueRange.endInclusive)
    val stepSize = (valueRange.endInclusive - valueRange.start) / (steps + 1)
    val snapped = valueRange.start + ((raw - valueRange.start) / stepSize).roundToInt() * stepSize
    return snapped.coerceIn(valueRange.start, valueRange.endInclusive)
}
