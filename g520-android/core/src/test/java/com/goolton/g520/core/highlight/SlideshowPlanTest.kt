package com.goolton.g520.core.highlight

import com.goolton.g520.core.model.PhotoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlideshowPlanTest {

    private fun photo(name: String, tSec: Long): PhotoItem = PhotoItem(
        localPath = "/tmp/$name",
        fileName = name,
        mediaId = null,
        photoId = null,
        takenAtMs = tSec * 1000L,
        emotion = 90,
        latitude = null,
        longitude = null,
        metaOk = true
    )

    private fun plan(vararg photos: PhotoItem, config: SlideshowPlan.Config = SlideshowPlan.Config()) =
        SlideshowPlan.chronological(photos.toList(), config)

    @Test
    fun `empty plan has no frame and never advances`() {
        val p = SlideshowPlan.chronological(emptyList())
        assertEquals(0, p.size)
        assertEquals(-1, p.currentFrame)
        assertEquals(0, p.currentOrdinal)
        assertFalse(p.hasNext)
        assertEquals(SlideshowPlan.Step.NONE, p.advance())
    }

    @Test
    fun `single photo never advances so music is not restarted`() {
        val p = plan(photo("a.jpg", 10))
        assertEquals(1, p.size)
        assertFalse(p.hasNext)
        assertEquals(SlideshowPlan.Step.NONE, p.advance())
        assertEquals(SlideshowPlan.Step.NONE, p.advance())
        assertEquals(0, p.currentFrame)
    }

    @Test
    fun `chronological order is oldest first`() {
        val p = plan(photo("late.jpg", 300), photo("early.jpg", 100), photo("mid.jpg", 200))
        assertEquals(listOf(1, 2, 0), p.order())
        assertEquals(1, p.currentFrame)
        assertEquals(SlideshowPlan.Step.MOVED, p.advance())
        assertEquals(2, p.currentFrame)
        assertEquals(SlideshowPlan.Step.MOVED, p.advance())
        assertEquals(0, p.currentFrame)
    }

    @Test
    fun `reverse chronological plays newest first`() {
        val p = SlideshowPlan.reverseChronological(
            listOf(photo("early.jpg", 100), photo("late.jpg", 300))
        )
        assertEquals(listOf(1, 0), p.order())
        assertEquals(1, p.currentFrame)
    }

    @Test
    fun `same timestamp is broken by file name so order is stable`() {
        val p = plan(photo("b.jpg", 100), photo("a.jpg", 100))
        assertEquals(listOf(1, 0), p.order())  // a.jpg 在前
    }

    @Test
    fun `loop wraps to the first frame`() {
        val p = plan(photo("a.jpg", 1), photo("b.jpg", 2))
        assertEquals(SlideshowPlan.Step.MOVED, p.advance())
        assertEquals(SlideshowPlan.Step.MOVED, p.advance())
        // 第二张之后回到第一张（a.jpg 是下标 0）
        assertEquals(0, p.currentFrame)
        assertEquals(1, p.currentOrdinal)
    }

    @Test
    fun `without loop it stops at the last frame`() {
        val config = SlideshowPlan.Config(loop = false)
        val p = plan(photo("a.jpg", 1), photo("b.jpg", 2), config = config)
        assertEquals(SlideshowPlan.Step.MOVED, p.advance())
        assertFalse(p.hasNext)
        assertEquals(SlideshowPlan.Step.ENDED, p.advance())
        assertEquals(SlideshowPlan.Step.ENDED, p.advance())
        assertEquals(1, p.currentFrame)
    }

    @Test
    fun `reset returns to the first frame on every entry`() {
        val p = plan(photo("a.jpg", 1), photo("b.jpg", 2), photo("c.jpg", 3))
        p.advance()
        p.advance()
        assertEquals(3, p.currentOrdinal)
        p.reset()
        assertEquals(1, p.currentOrdinal)
        assertEquals(0, p.currentFrame)
    }

    @Test
    fun `jumpTo clamps out of range`() {
        val p = plan(photo("a.jpg", 1), photo("b.jpg", 2))
        p.jumpTo(99)
        assertEquals(1, p.currentFrame)
        p.jumpTo(-5)
        assertEquals(0, p.currentFrame)
    }

    @Test
    fun `config rejects transition longer than interval`() {
        val e = runCatching {
            SlideshowPlan.Config(intervalMs = 500, transitionMs = 800)
        }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }

    @Test
    fun `config rejects non positive interval`() {
        assertTrue(
            runCatching { SlideshowPlan.Config(intervalMs = 0) }.exceptionOrNull()
                is IllegalArgumentException
        )
    }
}
