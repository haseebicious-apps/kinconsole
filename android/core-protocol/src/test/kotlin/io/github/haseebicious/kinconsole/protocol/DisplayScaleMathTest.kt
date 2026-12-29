package io.github.haseebicious.kinconsole.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayScaleMathTest {

    @Test
    fun preservesAspectRatioInPortraitAndLandscapeAndAlignsTo16() {
        // Landscape 16:10 tablet (2560x1600) capped to 720p short edge -> 1152x720
        val land = DisplayScaleMath.computeAlignedSize(2560, 1600, maxShortEdge = 720)
        assertEquals(0, land.width % 16)
        assertEquals(0, land.height % 16)
        assertEquals(1152, land.width)
        assertEquals(720, land.height)

        // Portrait 16:10 tablet (1600x2560) capped to 720p short edge -> 720x1152
        val port = DisplayScaleMath.computeAlignedSize(1600, 2560, maxShortEdge = 720)
        assertEquals(0, port.width % 16)
        assertEquals(0, port.height % 16)
        assertEquals(720, port.width)
        assertEquals(1152, port.height)

        // Does not upscale displays smaller than maxShortEdge
        val small = DisplayScaleMath.computeAlignedSize(800, 480, maxShortEdge = 720)
        assertEquals(800, small.width)
        assertEquals(480, small.height)
        assertTrue(small.width % 16 == 0 && small.height % 16 == 0)
    }
}
