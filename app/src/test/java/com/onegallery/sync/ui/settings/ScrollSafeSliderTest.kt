package com.onegallery.sync.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ScrollSafeSliderTest {
    @Test
    fun verticalScrollDoesNotCountAsAdjustment() {
        assertEquals(
            SliderGestureIntent.SCROLL,
            sliderGestureIntent(dx = 4f, dy = 30f, slop = 18f, horizontalAlready = false, verticalAlready = false),
        )
    }

    @Test
    fun horizontalDragAdjustsTheBar() {
        assertEquals(
            SliderGestureIntent.ADJUST,
            sliderGestureIntent(dx = 30f, dy = 4f, slop = 18f, horizontalAlready = false, verticalAlready = false),
        )
        assertEquals(
            SliderGestureIntent.ADJUST,
            sliderGestureIntent(dx = 24f, dy = 24f, slop = 18f, horizontalAlready = false, verticalAlready = false),
        )
    }

    @Test
    fun thumbDragStartsBeforeTheFullScrollSlop() {
        assertEquals(
            SliderGestureIntent.ADJUST,
            sliderGestureIntent(
                dx = 12f,
                dy = 3f,
                slop = 18f,
                horizontalAlready = false,
                verticalAlready = false,
                startedOnThumb = true,
            ),
        )
        assertEquals(
            SliderGestureIntent.SCROLL,
            sliderGestureIntent(
                dx = 2f,
                dy = 30f,
                slop = 18f,
                horizontalAlready = false,
                verticalAlready = false,
                startedOnThumb = true,
            ),
        )
    }

    @Test
    fun thumbHitUsesTheCurrentValue() {
        assertEquals(true, sliderThumbHit(50f, 100f, 50f, 0f..100f, thumbRadius = 12f))
        assertEquals(false, sliderThumbHit(10f, 100f, 50f, 0f..100f, thumbRadius = 12f))
    }

    @Test
    fun smallMoveWaitsForADeliberateGesture() {
        assertEquals(
            SliderGestureIntent.WAIT,
            sliderGestureIntent(dx = 6f, dy = 5f, slop = 18f, horizontalAlready = false, verticalAlready = false),
        )
    }

    @Test
    fun valueFollowsTheHorizontalPosition() {
        assertEquals(15f, sliderValueAt(0f, 100f, 15f..720f, steps = 0))
        assertEquals(720f, sliderValueAt(100f, 100f, 15f..720f, steps = 0))
    }
}
