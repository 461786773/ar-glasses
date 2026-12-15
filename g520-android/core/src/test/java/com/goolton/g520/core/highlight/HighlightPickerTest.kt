package com.goolton.g520.core.highlight

import com.goolton.g520.core.model.PhotoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * [HighlightPicker] 单测：覆盖时间边界、链式相邻、区间首尾、无情绪照片等容易写错的分支。
 *
 * 时区固定为 `Asia/Shanghai`，避免 CI 机器 TZ 不同导致日界断言飘移。
 */
class HighlightPickerTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val day: Long = LocalDate.of(2026, 12, 15).atStartOfDay(zone).toInstant().toEpochMilli()
    private val range = HighlightPicker.DayRange.of(2026, 12, 11, 2026, 12, 30)

    /** `tSec` 是相对 2026-12-15 00:00:00 的秒数。 */
    private fun photo(tSec: Long, emotion: Int?, name: String = "p${tSec}s.jpg"): PhotoItem =
        PhotoItem(
            localPath = "/tmp/$name",
            fileName = name,
            mediaId = null,
            photoId = null,
            takenAtMs = day + tSec * 1000L,
            emotion = emotion,
            latitude = null,
            longitude = null,
            metaOk = true
        )

    private fun pick(vararg photos: PhotoItem, config: HighlightPicker.Config = HighlightPicker.Config()) =
        HighlightPicker.pick(photos.toList(), range, zone, config)

    // ---------- 核心规则 ----------

    @Test
    fun `十秒内相邻只留情绪最高的一张`() {
        val result = pick(
            photo(0, 30),
            photo(5, 92),
            photo(9, 60)
        )
        assertEquals(1, result.picked.size)
        assertEquals(92, result.picked.single().emotion)
        assertEquals(3, result.judged)
        assertEquals(1, result.clusters)
        assertEquals(2, result.collapsed)
    }

    @Test
    fun `间隔恰好十秒仍算同一组`() {
        val result = pick(photo(0, 40), photo(10, 80))
        assertEquals(1, result.picked.size)
        assertEquals(80, result.picked.single().emotion)
    }

    @Test
    fun `间隔超过十秒拆成两组且都保留`() {
        val result = pick(photo(0, 40), photo(11, 20))
        assertEquals(2, result.picked.size)
        // 输出按时间倒序
        assertEquals(listOf(20, 40), result.picked.map { it.emotion })
    }

    @Test
    fun `链式相邻的三张只保留最高的一张`() {
        // 0s 与 9s 相邻、9s 与 18s 相邻 → 同属一簇。
        // 「与上一张保留的比较」的错误写法会同时留下 0s 和 18s 两张。
        val result = pick(photo(0, 100), photo(9, 50), photo(18, 60))
        assertEquals(1, result.picked.size)
        assertEquals(100, result.picked.single().emotion)
        assertEquals(0L, (result.picked.single().takenAtMs - day) / 1000)
    }

    @Test
    fun `情绪相同保留更早拍摄的那张`() {
        val result = pick(photo(0, 80, "a.jpg"), photo(6, 80, "b.jpg"))
        assertEquals(1, result.picked.size)
        assertEquals("a.jpg", result.picked.single().fileName)
    }

    @Test
    fun `保留集合内任意两张间隔必然大于十秒`() {
        val photos = listOf(0L to 10, 3L to 55, 8L to 20, 19L to 70, 25L to 30, 27L to 90, 40L to 12)
            .map { (t, e) -> photo(t, e) }
        val picked = pick(*photos.toTypedArray()).picked.sortedBy { it.takenAtMs }
        assertTrue(picked.size >= 2)
        picked.zipWithNext { a, b ->
            assertTrue(
                "间隔 ${(b.takenAtMs - a.takenAtMs) / 1000}s 不应 <= 10s",
                b.takenAtMs - a.takenAtMs > HighlightPicker.DEFAULT_CLUSTER_GAP_MS
            )
        }
    }

    // ---------- 日期区间 ----------

    @Test
    fun `区间含首尾两天且排除区间外`() {
        val startMs = range.start.atStartOfDay(zone).toInstant().toEpochMilli()
        val endLastMs = range.endInclusive.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val result = HighlightPicker.pick(
            listOf(
                photoAt(startMs - 1, 99, "before.jpg"),
                photoAt(startMs, 10, "first.jpg"),
                photoAt(endLastMs, 20, "last.jpg"),
                photoAt(endLastMs + 1, 99, "after.jpg")
            ),
            range, zone
        )
        assertEquals(2, result.inRange)
        assertEquals(setOf("last.jpg", "first.jpg"), result.picked.map { it.fileName }.toSet())
    }

    @Test
    fun `天数按含首尾计算`() {
        assertEquals(20, range.days)
        assertEquals(1, HighlightPicker.DayRange.of(2026, 12, 11, 2026, 12, 11).days)
    }

    @Test
    fun `根据照片推导出的区间覆盖首尾拍摄日`() {
        val early = LocalDate.of(2026, 12, 11).atStartOfDay(zone).toInstant().toEpochMilli() + 1000
        val late = LocalDate.of(2026, 12, 30).atStartOfDay(zone).toInstant().toEpochMilli() + 1000
        val derived = HighlightPicker.DayRange.covering(
            listOf(photoAt(late, 10, "b.jpg"), photoAt(early, 20, "a.jpg")),
            zone
        )
        assertEquals(LocalDate.of(2026, 12, 11), derived?.start)
        assertEquals(LocalDate.of(2026, 12, 30), derived?.endInclusive)
        assertEquals(20, derived?.days)
    }

    @Test
    fun `没有可用照片时推导区间返回 null`() {
        assertEquals(null, HighlightPicker.DayRange.covering(emptyList(), zone))
        // takenAtMs <= 0 视为无时间，不参与推导
        assertEquals(null, HighlightPicker.DayRange.covering(listOf(photoAt(0, 10, "z.jpg")), zone))
    }

    @Test
    fun `推导出的区间能直接用于筛选且不丢照片`() {
        val photos = listOf(photo(0, 10, "a.jpg"), photo(120, 20, "b.jpg"))
        val derived = HighlightPicker.DayRange.covering(photos, zone)!!
        val result = HighlightPicker.pick(photos, derived, zone)
        assertEquals(2, result.inRange)
        assertEquals(2, result.picked.size)
    }

    @Test
    fun `区间外照片既不留也不参与分组`() {        // 23:59:58 在区间内、次日 00:00:03 在区间外：只剩一张，不应被合并成簇后再丢掉
        val startMs = range.start.atStartOfDay(zone).toInstant().toEpochMilli()
        val result = HighlightPicker.pick(
            listOf(
                photoAt(startMs - 2000, 90, "x.jpg"),
                photoAt(startMs + 3000, 50, "y.jpg")
            ),
            range, zone
        )
        assertEquals(1, result.picked.size)
        assertEquals("y.jpg", result.picked.single().fileName)
    }

    // ---------- 异常与统计 ----------

    @Test
    fun `无情绪照片与有情绪照片相邻时被合并`() {
        // 0s(70) / 10s(null) / 20s(20) 依次相邻 → 同属一簇，留下情绪最高的 70。
        // 无情绪那张不能因为「没有 emotion」就绕过分组。
        val result = pick(
            photo(0, 70, "a.jpg"),
            photo(10, null, "b.jpg"),
            photo(20, 20, "c.jpg")
        )
        assertEquals(1, result.picked.size)
        assertEquals("a.jpg", result.picked.single().fileName)
        assertEquals(2, result.judged)
        assertEquals(1, result.noEmotion)
        assertEquals(1, result.clusters)
        assertEquals(2, result.collapsed)
    }

    @Test
    fun `时间上孤立的无情绪照片被保留`() {
        val result = pick(
            photo(0, null, "solo.jpg"),
            photo(100, 30, "later.jpg")
        )
        assertEquals(2, result.picked.size)
        assertEquals(setOf("solo.jpg", "later.jpg"), result.picked.map { it.fileName }.toSet())
        assertEquals(1, result.noEmotion)
        assertEquals(2, result.clusters)
    }

    @Test
    fun `整簇都没有情绪时保留最早的一张`() {
        val result = pick(
            photo(0, null, "a.jpg"),
            photo(4, null, "b.jpg"),
            photo(9, null, "c.jpg")
        )
        assertEquals(1, result.picked.size)
        assertEquals("a.jpg", result.picked.single().fileName)
        assertEquals(1, result.clusters)
        assertEquals(2, result.collapsed)
    }

    @Test
    fun `全部没有情绪但彼此孤立时全部保留`() {
        val result = pick(photo(0, null, "a.jpg"), photo(50, null, "b.jpg"))
        assertEquals(2, result.picked.size)
        assertEquals(2, result.clusters)
        assertFalse(result.isEmpty)
    }

    @Test
    fun `空输入不崩`() {
        val result = HighlightPicker.pick(emptyList(), range, zone)
        assertTrue(result.isEmpty)
        assertEquals(0, result.inRange)
    }

    @Test
    fun `单张照片原样保留`() {
        val result = pick(photo(0, 1))
        assertEquals(1, result.picked.size)
        assertEquals(0, result.collapsed)
    }

    @Test
    fun `输出按拍摄时间倒序`() {
        val result = pick(photo(0, 10), photo(30, 20), photo(70, 30))
        assertEquals(listOf(30, 20, 10), result.picked.map { it.emotion })
    }

    @Test
    fun `相同时刻按文件名稳定排序`() {
        val a = photo(0, 50, "a.jpg")
        val b = photo(0, 50, "b.jpg")
        val first = HighlightPicker.pick(listOf(a, b), range, zone).picked.single()
        val second = HighlightPicker.pick(listOf(b, a), range, zone).picked.single()
        assertEquals("a.jpg", first.fileName)
        assertEquals("a.jpg", second.fileName)
    }

    // ---------- 可选参数 ----------

    @Test
    fun `阈值在聚类之后生效`() {
        val result = pick(
            photo(0, 30, "low.jpg"),
            photo(100, 90, "high.jpg"),
            config = HighlightPicker.Config(minEmotion = 50)
        )
        assertEquals(listOf("high.jpg"), result.picked.map { it.fileName })
        assertEquals(1, result.belowThreshold)
    }

    @Test
    fun `阈值会丢弃没有情绪的孤立照片`() {
        // 无情绪照片没有可比的分值，设了阈值就不该出现在结果里
        val result = pick(
            photo(0, null, "solo.jpg"),
            photo(100, 90, "high.jpg"),
            config = HighlightPicker.Config(minEmotion = 50)
        )
        assertEquals(listOf("high.jpg"), result.picked.map { it.fileName })
        assertEquals(1, result.belowThreshold)
    }

    @Test
    fun `结果按时间倒序截断`() {
        val result = pick(
            photo(0, 10),
            photo(100, 20),
            photo(200, 30),
            config = HighlightPicker.Config(maxResults = 2)
        )
        assertEquals(listOf(30, 20), result.picked.map { it.emotion })
    }

    @Test
    fun `自定义窗口生效`() {
        val result = pick(
            photo(0, 10),
            photo(15, 90),
            config = HighlightPicker.Config(clusterGapMs = 20_000)
        )
        assertEquals(1, result.picked.size)
        assertEquals(90, result.picked.single().emotion)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `非法区间直接报错`() {
        HighlightPicker.DayRange.of(2026, 12, 30, 2026, 12, 11)
    }

    @Test
    fun `进度回调覆盖全部候选`() {
        val seen = ArrayList<Pair<Int, Int>>()
        HighlightPicker.pick(
            listOf(photo(0, 10), photo(100, 20)),
            range, zone,
            onProgress = { done, total -> seen += done to total }
        )
        assertFalse(seen.isEmpty())
        assertEquals(0 to 2, seen.first())
        assertEquals(2 to 2, seen.last())
    }

    private fun photoAt(ms: Long, emotion: Int?, name: String): PhotoItem =
        PhotoItem(
            localPath = "/tmp/$name",
            fileName = name,
            mediaId = null,
            photoId = null,
            takenAtMs = ms,
            emotion = emotion,
            latitude = null,
            longitude = null,
            metaOk = true
        )
}
