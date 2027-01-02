package dev.armyja.cindylite.ui

import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.PictureSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSizingTest {
    @Test fun unknownMediaUsesCompactFourByThreePlaceholderWithStableHeights() {
        val groupMulti = mediaFrame(null, 278.dp, 118.dp, multiple = true, taskGallery = false)
        assertEquals(118.dp, groupMulti.height)
        assertTrue("group multi fallback should stay compact, got ${groupMulti.width}", groupMulti.width < 200.dp)
        assertEquals(118.dp * (4f / 3f), groupMulti.width)

        val groupSingle = mediaFrame(null, 278.dp, 202.dp, multiple = false, taskGallery = false)
        assertEquals(152.dp, groupSingle.height)
        assertTrue("group single fallback should stay compact, got ${groupSingle.width}", groupSingle.width < 278.dp)

        val taskMulti = mediaFrame(null, 338.dp, 156.dp, multiple = true, taskGallery = true)
        assertEquals(156.dp, taskMulti.height)
        assertEquals(208.dp, taskMulti.width)

        val taskSingle = mediaFrame(null, 338.dp, 250.dp, multiple = false, taskGallery = true)
        assertEquals(188.dp, taskSingle.height)
        assertTrue("task single fallback should stay compact, got ${taskSingle.width}", taskSingle.width < 338.dp)

        // Narrow viewport still clamps width to limit.
        val narrow = mediaFrame(null, 120.dp, 118.dp, multiple = true, taskGallery = false)
        assertEquals(120.dp, narrow.width)
        assertEquals(118.dp, narrow.height)
    }

    @Test fun resolveMediaSizePrefersTrustedThenReportedThenDecodedWithoutJitter() {
        val trusted = PictureSize.of(1200, 800)
        val reported = PictureSize.of(512, 341)
        val decoded = PictureSize.of(512, 340)

        assertNull(resolveMediaSize(null, null, null))
        assertEquals(decoded, resolveMediaSize(null, null, decoded))
        assertEquals(reported, resolveMediaSize(null, reported, decoded))
        assertEquals(trusted, resolveMediaSize(trusted, reported, decoded))
        assertEquals(trusted, resolveMediaSize(trusted, null, decoded))
    }

    @Test fun knownPortraitAndLandscapeFramesMatchExactlyWithoutWideFallbackPadding() {
        val portrait = mediaFrame(PictureSize.of(900, 1600), 278.dp, 118.dp, multiple = true, taskGallery = false)
        assertEquals(118.dp, portrait.height)
        assertEquals(pictureFrame(PictureSize.of(900, 1600), 278.dp, 118.dp), portrait)
        assertTrue(portrait.width < 100.dp)

        val landscape = mediaFrame(PictureSize.of(1600, 900), 338.dp, 156.dp, multiple = true, taskGallery = true)
        assertEquals(156.dp, landscape.height)
        assertEquals(pictureFrame(PictureSize.of(1600, 900), 338.dp, 156.dp), landscape)
    }

    @Test fun staleOrStoppedCallbacksAreRejectedWhileKnownSizeSurvivesRetryAndCacheHit() {
        val known = PictureSize.of(900, 1600)
        val thumb = PictureSize.of(512, 910)

        // Cancelled/stopped load job or ready=false rejects late callback writes.
        assertFalse(acceptMediaSize(active = false, current = null))
        assertFalse(acceptMediaSize(active = false, current = known))
        // Active load accepts first size only, preventing rounded thumbnail overwrite.
        assertTrue(acceptMediaSize(active = true, current = null))
        assertFalse(acceptMediaSize(active = true, current = known))

        // Cold load resolves once callback arrives; retry keeps known bounds instead of resetting wide.
        val afterColdCallback = resolveMediaSize(trusted = null, reported = known, decoded = null)
        assertEquals(known, afterColdCallback)
        assertEquals(mediaFrame(known, 278.dp, 118.dp, multiple = true, taskGallery = false),
            mediaFrame(afterColdCallback, 278.dp, 118.dp, multiple = true, taskGallery = false))
        // Warm cache hit uses trusted size directly even if decoded size differs slightly.
        assertEquals(known, resolveMediaSize(trusted = known, reported = thumb, decoded = thumb))
    }
}
