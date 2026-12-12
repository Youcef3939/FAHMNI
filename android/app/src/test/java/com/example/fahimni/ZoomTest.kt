package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomTest {

    // A 1000 x 1600 view with a 750 x 1000 photo: fitted to the width, with bands above and below.
    private val area = ZoomArea.fit(1000f, 1600f, 750, 1000)

    private fun same(expected: Float, actual: Float) = assertEquals(expected, actual, 0.01f)

    @Test
    fun the_photo_is_fitted_whole_inside_the_view() {
        same(1000f, area.photoWidth)
        same(1333.33f, area.photoHeight)
        same(0f, ZoomArea.fit(1000f, 1600f, 0, 0).photoWidth)
    }

    @Test
    fun what_is_under_the_fingers_stays_there() {
        // The point 200 right of and 100 below the middle, at twice the size.
        val zoom = Zoom().transform(700f, 900f, 0f, 0f, 2f, area)
        same(2f, zoom.scale)
        same(700f, 500f + 200f * zoom.scale + zoom.x)
        same(900f, 800f + 100f * zoom.scale + zoom.y)
    }

    @Test
    fun the_zoom_stays_between_the_whole_photo_and_five_times() {
        same(5f, Zoom().transform(500f, 800f, 0f, 0f, 50f, area).scale)
        assertEquals(Zoom(), Zoom(2f, 300f, 200f).transform(500f, 800f, 0f, 0f, 0.1f, area))
    }

    @Test
    fun the_photo_cannot_be_dragged_off_the_screen() {
        val zoom = Zoom(2f).transform(500f, 800f, 9_000f, -9_000f, 1f, area)
        same(500f, zoom.x)      // (1000 x 2 - 1000) / 2
        same(-533.33f, zoom.y)  // (1333 x 2 - 1600) / 2
        // Not zoomed: it does not move at all.
        assertEquals(Zoom(), Zoom().transform(500f, 800f, 300f, 300f, 1f, area))
    }

    @Test
    fun double_tap_zooms_where_tapped_and_back() {
        val zoomed = Zoom().doubleTap(500f, 800f, area)
        same(2.5f, zoomed.scale)
        same(0f, zoomed.x)
        assertEquals(Zoom(), zoomed.doubleTap(100f, 100f, area))
    }
}
