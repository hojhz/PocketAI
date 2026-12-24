package com.pocketmoe.app.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerateRequestImagesTest {
    @Test
    fun defaultsKeepLegacySingleImagePathUntouched() {
        val request = GenerateRequest(prompt = "hi")

        assertNull(request.imageRgb)
        assertTrue(request.images.isEmpty())
    }

    @Test
    fun multipleImagesArePreservedInOrder() {
        val first = ImageInput(ByteArray(12) { it.toByte() }, 2, 2)
        val second = ImageInput(ByteArray(27) { 1 }, 3, 3)
        val request = GenerateRequest(prompt = "compare", images = listOf(first, second))

        assertEquals(2, request.images.size)
        assertSame(first, request.images[0])
        assertSame(second, request.images[1])
        assertEquals(2, request.images[0].width)
        assertEquals(2, request.images[0].height)
        assertEquals(12, request.images[0].rgb.size)
        assertEquals(9, request.images[1].width * request.images[1].height)
    }

    @Test
    fun legacySingleImageFieldsRemainUsableAlongsideImages() {
        val legacyRgb = ByteArray(3)
        val request = GenerateRequest(
            prompt = "see",
            imageRgb = legacyRgb,
            imageWidth = 1,
            imageHeight = 1,
            images = listOf(ImageInput(ByteArray(3), 1, 1)),
        )

        assertSame(legacyRgb, request.imageRgb)
        assertEquals(1, request.images.size)
        assertEquals(1, request.imageWidth)
        assertEquals(1, request.imageHeight)
    }
}
