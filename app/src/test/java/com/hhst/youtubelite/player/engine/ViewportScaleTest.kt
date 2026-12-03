package com.hhst.youtubelite.player.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportScaleTest {
    @Test fun `1080p phone treats its short side as 720 px`() {
        assertEquals(720f / 1080f, viewportScale(1080 to 2160, 360), 1e-6f)
        assertEquals(720f / 1080f, viewportScale(2160 to 1080, 360), 1e-6f) // landscape: same short side
    }

    @Test fun `1440p phone scales harder`() {
        assertEquals(0.5f, viewportScale(1440 to 3200, 411), 1e-6f)
    }

    @Test fun `small screens and tablets keep their real pixels`() {
        assertEquals(1f, viewportScale(720 to 1600, 360))
        assertEquals(1f, viewportScale(1600 to 2560, 800))
    }
}
