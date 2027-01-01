package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class BuddyPortraitTest : LocalizedTest() {
    private fun minimalPng(width: Int = 16, height: Int = 16): ByteArray {
        val header = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
            0x49, 0x48, 0x44, 0x52,
            (width ushr 24).toByte(), (width ushr 16).toByte(), (width ushr 8).toByte(), width.toByte(),
            (height ushr 24).toByte(), (height ushr 16).toByte(), (height ushr 8).toByte(), height.toByte(),
            0x08, 0x02, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x49, 0x45, 0x4E, 0x44,
            0x00, 0x00, 0x00, 0x00
        )
        return header
    }

    private fun minimalJpeg(width: Int = 16, height: Int = 16): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x07, 0x08,
        (height ushr 8).toByte(), height.toByte(),
        (width ushr 8).toByte(), width.toByte(),
        0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02,
        0x00,
        0xFF.toByte(), 0xD9.toByte()
    )

    @Test fun nativeArtSpecIsDeterministicAndAllShapeParametersStayNormalized() {
        val first = buddyPortraitArt(42L)
        assertEquals(first, buddyPortraitArt(42L))
        assertNotEquals(first, buddyPortraitArt(43L))
        assertEquals(BUDDY_PORTRAIT_SIZE, first.width)
        assertEquals(BUDDY_PORTRAIT_SIZE, first.height)
        assertTrue(first.bandAngle in -40f..40f)
        assertTrue(first.bandHalfWidth in 0.055f..0.095f)
        assertTrue(first.bandAlpha in 0..255)
        assertTrue(first.dots.size in 3..5)
        assertTrue((first.backgroundTop ushr 24) == 0xFF)
        assertTrue((first.backgroundBottom ushr 24) == 0xFF)
        for (circle in listOf(first.mainCircle, first.secondCircle) + first.dots) {
            assertTrue(circle.x in 0f..1f)
            assertTrue(circle.y in 0f..1f)
            assertTrue(circle.radius > 0f && circle.radius < 0.5f)
            assertTrue(circle.alpha in 0..255)
            assertTrue((circle.color ushr 24) == 0xFF)
        }
        assertTrue(first.mainCircle.x != first.secondCircle.x || first.mainCircle.y != first.secondCircle.y)
        assertTrue(first.ring.x in 0f..1f && first.ring.y in 0f..1f)
        assertTrue(first.ring.outerRadius > first.ring.innerRadius && first.ring.innerRadius > 0f)
    }

    @Test fun compressionPolicyIsDeterministicAndFinalFallbackFitsProtocolBudget() {
        val steps = BUDDY_PORTRAIT_COMPRESSION_STEPS
        assertEquals(BUDDY_PORTRAIT_SIZE, steps.first().size)
        assertTrue(steps.zipWithNext().all { (a, b) -> b.size < a.size && b.quality < a.quality })
        assertEquals(48, steps.last().size)
        assertTrue(buddyPortraitRawBudgetBase64(steps.last().size) < BUDDY_PORTRAIT_MAX_BASE64)
        assertTrue(buddyPortraitRawBudgetBase64(BUDDY_PORTRAIT_SIZE) > BUDDY_PORTRAIT_MAX_BASE64)
    }

    @Test fun validationRequiresRealStructureAndDimensionsInsteadOfMagicStub() {
        val png = Base64.getEncoder().encodeToString(minimalPng(32, 24))
        val jpeg = Base64.getEncoder().encodeToString(minimalJpeg(64, 48))
        assertTrue(validBuddyPortrait(png))
        assertTrue(validBuddyPortrait(jpeg))
        assertEquals(BuddyPortraitDimensions(32, 24, "image/png"), buddyPortraitDimensions(minimalPng(32, 24)))
        assertEquals(BuddyPortraitDimensions(64, 48, "image/jpeg"), buddyPortraitDimensions(minimalJpeg(64, 48)))

        val jpegMagicOnly = Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        val pngMagicOnly = Base64.getEncoder().encodeToString(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        )
        assertFalse(validBuddyPortrait(jpegMagicOnly))
        assertFalse(validBuddyPortrait(pngMagicOnly))
        assertFalse(validBuddyPortrait(""))
        assertFalse(validBuddyPortrait("data:image/png;base64,$png"))
        assertFalse(validBuddyPortrait(" $png"))
        assertFalse(validBuddyPortrait(Base64.getEncoder().encodeToString("not an image".toByteArray())))
        assertFalse(validBuddyPortrait("A".repeat(BUDDY_PORTRAIT_MAX_BASE64 + 4)))
        assertFalse(validBuddyPortrait(Base64.getEncoder().encodeToString(minimalPng(0, 16))))
        assertFalse(validBuddyPortrait(Base64.getEncoder().encodeToString(
            minimalJpeg(BUDDY_PORTRAIT_MAX_DIMENSION + 1, 16)
        )))
        assertNull(buddyPortraitDimensions(minimalPng(16, 16).copyOf(20)))
    }

    @Test fun sampleSizeBoundsDecodeAndCropUsesCenterSquare() {
        assertEquals(1, buddyPortraitSampleSize(1024, 768))
        assertEquals(2, buddyPortraitSampleSize(1025, 768))
        assertEquals(4, buddyPortraitSampleSize(4000, 3000))
        assertEquals(1, buddyPortraitSampleSize(0, 100))
        assertEquals(BuddyPortraitCrop(100, 0, 400), buddyPortraitCrop(600, 400))
        assertEquals(BuddyPortraitCrop(0, 100, 400), buddyPortraitCrop(400, 600))
        assertNull(buddyPortraitCrop(0, 10))
        assertNotNull(buddyPortraitCrop(1, 1))
    }
}
