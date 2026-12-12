package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Test

class PaperGeometryTest {

    @Test
    fun orderCorners_sortsUnorderedAxisAlignedRectangle() {
        val shuffled = listOf(
            Corner(800.0, 1200.0), // bottom-right
            Corner(100.0, 200.0),  // top-left
            Corner(100.0, 1200.0), // bottom-left
            Corner(800.0, 200.0),  // top-right
        )
        val ordered = PaperGeometry.orderCorners(shuffled)
        assertEquals(Corner(100.0, 200.0), ordered[0])  // TL
        assertEquals(Corner(800.0, 200.0), ordered[1])  // TR
        assertEquals(Corner(800.0, 1200.0), ordered[2]) // BR
        assertEquals(Corner(100.0, 1200.0), ordered[3]) // BL
    }

    @Test
    fun orderCorners_handlesTiltedPerspectiveQuad() {
        val tilted = listOf(
            Corner(760.0, 180.0),  // TR
            Corner(140.0, 1180.0), // BL
            Corner(180.0, 220.0),  // TL
            Corner(840.0, 1240.0), // BR
        )
        val ordered = PaperGeometry.orderCorners(tilted)
        assertEquals(Corner(180.0, 220.0), ordered[0])
        assertEquals(Corner(760.0, 180.0), ordered[1])
        assertEquals(Corner(840.0, 1240.0), ordered[2])
        assertEquals(Corner(140.0, 1180.0), ordered[3])
    }

    @Test
    fun targetDimensions_preservesAspectRatioUsingMaxEdges() {
        val ordered = listOf(
            Corner(100.0, 100.0),
            Corner(700.0, 100.0),  // top width = 600
            Corner(750.0, 900.0),  // bottom width = 650, right height ~ 801.56
            Corner(100.0, 900.0),  // left height = 800
        )
        val dims = PaperGeometry.targetDimensions(ordered)
        assertEquals(650, dims.width)
        assertEquals(802, dims.height)
    }

    @Test
    fun detectionDimensions_capsWidthAt1024WithoutUpscaling() {
        assertEquals(Dimensions(1024, 768), PaperGeometry.detectionDimensions(4000, 3000))
        assertEquals(Dimensions(800, 600), PaperGeometry.detectionDimensions(800, 600))
        assertEquals(Dimensions(0, 0), PaperGeometry.detectionDimensions(0, 600))
    }

    @Test
    fun cappedDimensions_capsLongEdgeAt1600() {
        assertEquals(Dimensions(1200, 1600), PaperGeometry.cappedDimensions(2400, 3200))
        assertEquals(Dimensions(1600, 900), PaperGeometry.cappedDimensions(3200, 1800))
        assertEquals(Dimensions(1000, 1400), PaperGeometry.cappedDimensions(1000, 1400))
    }
}
