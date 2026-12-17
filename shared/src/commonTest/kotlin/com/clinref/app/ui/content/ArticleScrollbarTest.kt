package com.clinref.app.ui.content

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleScrollbarTest {

    @Test
    fun `viewport metrics compute fractions and scrollability accurately`() {
        val nonScrollable = ArticleViewportMetrics(scrollY = 0f, viewportHeight = 800f, contentHeight = 800f)
        assertFalse(nonScrollable.isScrollable)
        assertEquals(0f, nonScrollable.maxScrollY, 0.001f)
        assertEquals(0f, nonScrollable.scrollFraction, 0.001f)

        val scrollable = ArticleViewportMetrics(scrollY = 600f, viewportHeight = 800f, contentHeight = 2000f)
        assertTrue(scrollable.isScrollable)
        assertEquals(1200f, scrollable.maxScrollY, 0.001f)
        assertEquals(0.5f, scrollable.scrollFraction, 0.001f)
        assertEquals(0.4f, scrollable.viewportFraction, 0.001f)
    }

    @Test
    fun `computeThumbGeometry clamps minimum thumb height and preserves endpoint alignment`() {
        val longDoc = ArticleViewportMetrics(scrollY = 9000f, viewportHeight = 1000f, contentHeight = 10000f)
        val geom = computeThumbGeometry(
            metrics = longDoc,
            trackHeightPx = 500f,
            minThumbHeightPx = 80f
        )

        assertTrue(geom.isScrollable)
        // Raw thumb would be 0.1 * 500 = 50px, so clamped to 80px
        assertEquals(80f, geom.thumbHeightPx, 0.001f)
        // At scrollY = 9000 / 9000 = 1.0, thumb bottom aligns with track bottom (500 - 80 = 420)
        assertEquals(420f, geom.thumbTopPx, 0.001f)
    }

    @Test
    fun `dragOffsetToScrollFraction maps grab offset cleanly across track`() {
        // Track 500px, thumb 100px -> available travel 400px; grabbed at 25px inside thumb
        assertEquals(0f, dragOffsetToScrollFraction(25f, 100f, 500f, 25f), 0.001f)
        assertEquals(0.5f, dragOffsetToScrollFraction(225f, 100f, 500f, 25f), 0.001f)
        assertEquals(1f, dragOffsetToScrollFraction(425f, 100f, 500f, 25f), 0.001f)
        // Clamps out-of-bounds drag pointers
        assertEquals(0f, dragOffsetToScrollFraction(-50f, 100f, 500f, 25f), 0.001f)
        assertEquals(1f, dragOffsetToScrollFraction(700f, 100f, 500f, 25f), 0.001f)
    }

    @Test
    fun `ArticleWebViewController clamps and forwards scrollToFraction`() {
        val controller = ArticleWebViewController()
        val fractions = mutableListOf<Float>()
        controller.bindPlatform(
            scrollToSection = {},
            findAll = {},
            clearFindMatches = {},
            findNext = {},
            scrollToFraction = { fractions.add(it) }
        )

        controller.scrollToFraction(-0.4f)
        controller.scrollToFraction(0.35f)
        controller.scrollToFraction(1.8f)

        assertEquals(listOf(0f, 0.35f, 1f), fractions)

        controller.unbindPlatform()
        controller.scrollToFraction(0.5f)
        assertEquals(3, fractions.size)
    }
}
