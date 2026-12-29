package com.lumen.tv

import com.lumen.tv.data.PeekEntry
import com.lumen.tv.data.SizeBucket
import com.lumen.tv.data.Slide
import com.lumen.tv.data.SlideItem
import com.lumen.tv.data.SlideWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure-logic tests for the slideshow's local slide window. */
class SlideWindowTest {
    private fun slide(position: Long, total: Long = 10L) =
        Slide(position, total, SlideItem(id = position, taken_at = 0, tz_offset = 0, image_url = "/$position"))

    @Test
    fun lookupHitsOnlyForMatchingBucketAndTotal() {
        val window = SlideWindow(maxSize = 5)
        window.remember(slide(3), SizeBucket.P1080)
        assertEquals(3L, window.lookup(3, SizeBucket.P1080, 10L)?.position)
        assertNull(window.lookup(3, SizeBucket.P720, 10L))
        assertNull(window.lookup(3, SizeBucket.P1080, 9L))
    }

    @Test
    fun bucketChangeClearsPreviousEntries() {
        val window = SlideWindow(maxSize = 5)
        window.remember(slide(3), SizeBucket.P1080)
        window.remember(slide(4), SizeBucket.P720)
        assertNull(window.lookup(3, SizeBucket.P720, 10L))
        assertEquals(4L, window.lookup(4, SizeBucket.P720, 10L)?.position)
    }

    @Test
    fun addTrimsToMaxSizeAroundCenter() {
        val window = SlideWindow(maxSize = 3)
        window.add((0..9).map { PeekEntry(it.toLong(), slide(it.toLong()).item) }, 10L, SizeBucket.P1080, center = 5L)
        assertEquals(3, window.keys().size)
        assertEquals(5L, window.lookup(5, SizeBucket.P1080, 10L)?.position)
        assertNull(window.lookup(0, SizeBucket.P1080, 10L))
    }
}
