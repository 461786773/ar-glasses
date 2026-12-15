package com.goolton.g520.qc.cluster

import com.goolton.g520.qc.QcConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventGrouperTest {

    private val base = QcConfig()

    private fun item(index: Int, seconds: Long, v: FloatArray = floatArrayOf(1f, 0f)) =
        EventGrouper.Item(index, seconds * 1000L, v)

    @Test
    fun `session splits when gap exceeds threshold`() {
        val items = listOf(
            item(0, 0),
            item(1, 600),
            item(2, 1800),
        )
        val sessions = EventGrouper.splitSessions(items, base)
        assertEquals(2, sessions.size)
        assertEquals(listOf(0, 1), sessions[0].map { it.index })
        assertEquals(listOf(2), sessions[1].map { it.index })
    }

    @Test
    fun `gap exactly at threshold stays in same session`() {
        val items = listOf(item(0, 0), item(1, base.sessionGapMs / 1000))
        val sessions = EventGrouper.splitSessions(items, base)
        assertEquals(1, sessions.size)
    }

    @Test
    fun `session span cap splits long continuous shooting`() {
        // 每 10 分钟一张、连续 130 分钟：相邻间隔都没超，但总跨度超过 2 小时
        val items = (0..13).map { item(it, it * 600L) }
        val sessions = EventGrouper.splitSessions(items, base)
        assertEquals(2, sessions.size)
        assertEquals(13, sessions[0].size)  // 0..120 分钟（含 120 分钟这一张）
        assertEquals(1, sessions[1].size)   // 130 分钟
    }

    @Test
    fun `session size cap chunks large bursts`() {
        val config = base.copy(maxSessionPhotos = 2)
        val items = (0..4).map { item(it, it * 60L) }
        val sessions = EventGrouper.splitSessions(items, config)
        assertEquals(listOf(2, 2, 1), sessions.map { it.size })
    }

    @Test
    fun `similar vectors in one session join the same group`() {
        val items = listOf(
            item(0, 0, floatArrayOf(1f, 0f)),
            item(1, 5, floatArrayOf(0.99f, 0.1f)),
            item(2, 10, floatArrayOf(0f, 1f)),
        )
        val groups = EventGrouper.group(items, base)
        assertEquals(2, groups.size)
        assertEquals(listOf(0, 1), groups[0].memberIndices)
        assertEquals(listOf(2), groups[1].memberIndices)
    }

    @Test
    fun `groups are ordered by start time`() {
        val items = listOf(
            item(0, 120, floatArrayOf(0f, 1f)),
            item(1, 0, floatArrayOf(1f, 0f)),
        )
        val groups = EventGrouper.group(items, base)
        assertEquals(0L, groups[0].startMs)
        assertEquals(120_000L, groups[1].startMs)
    }

    @Test
    fun `single photo session becomes its own group`() {
        val groups = EventGrouper.group(listOf(item(7, 42)), base)
        assertEquals(1, groups.size)
        assertEquals(listOf(7), groups[0].memberIndices)
        assertEquals(42_000L, groups[0].startMs)
        assertEquals(42_000L, groups[0].endMs)
    }

    @Test
    fun `empty input returns no groups`() {
        assertTrue(EventGrouper.group(emptyList(), base).isEmpty())
    }
}
