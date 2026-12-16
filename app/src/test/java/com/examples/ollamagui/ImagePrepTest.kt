package com.examples.ollamagui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagePrepTest {

    @Test
    fun needsConversion_rules() {
        assertTrue(ImagePrep.needsConversion("image/heic", 100))
        assertTrue(ImagePrep.needsConversion("image/jpeg", 4_000_000))
        // History resends images inline (Gemini caps a request near 20 MB): keep each small.
        assertTrue(ImagePrep.needsConversion("image/jpeg", 2_000_000))
        assertFalse(ImagePrep.needsConversion("image/png", 1000))
        assertFalse(ImagePrep.needsConversion("IMAGE/WEBP", 1000))
    }

    @Test
    fun targetSize_keepsAspectWithinMaxSide() {
        assertEquals(1568 to 1176, ImagePrep.targetSize(4032, 3024))
        assertEquals(1176 to 1568, ImagePrep.targetSize(3024, 4032))
        assertEquals(800 to 600, ImagePrep.targetSize(800, 600))
    }
}
