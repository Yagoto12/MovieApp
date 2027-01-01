package com.yagoto12.movieapp.distributed

import org.junit.Assert.assertEquals
import org.junit.Test

class OutputResolutionTest {

    @Test
    fun upscale1080pLandscapeToWqhdAnd4k() {
        assertEquals(1920 to 1080, OutputResolution.ORIGINAL.computeDimensions(1920, 1080))
        assertEquals(2560 to 1440, OutputResolution.WQHD_1440P.computeDimensions(1920, 1080))
        assertEquals(3840 to 2160, OutputResolution.UHD_4K.computeDimensions(1920, 1080))
    }

    @Test
    fun upscale1080pPortraitToWqhdAnd4k() {
        assertEquals(1440 to 2560, OutputResolution.WQHD_1440P.computeDimensions(1080, 1920))
        assertEquals(2160 to 3840, OutputResolution.UHD_4K.computeDimensions(1080, 1920))
    }
}
