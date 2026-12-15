package com.goolton.g520.mvp

import com.goolton.g520.core.media.PhotoMeta
import com.goolton.g520.core.media.PhotoMetaReader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 业务 JSON 解析的 JVM 单测。
 *
 * 契约（眼镜端 `com.goolton.eegservice` 写入 EXIF `ImageDescription`）：
 * `id` 业务 photo_id、`path` 相对路径、`emotion` 整数、`timestamp` 本地时间、
 * `gps.lat`/`gps.lon` 允许为 null；媒体文件名带 `EEG_` 前缀。
 */
class PhotoMetaReaderTest {

    /** 2026-11-01 15:17:00 按本机时区换算；不写死常量，避免测试依赖运行机器的时区。 */
    private val expectedTs = LocalDateTime.of(2026, 11, 1, 15, 17, 0)
        .atZone(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()

    private val sample = """
        {
          "id": "b001_i001",
          "path": "batch_001/b001_i001.jpg",
          "emotion": 96,
          "timestamp": "2026-11-01 15:17:00",
          "gps": {
            "lat": 30.25,
            "lon": 120.15
          }
        }
    """.trimIndent()

    @Test
    fun `完整业务 JSON 全部字段解析正确`() {
        val meta = PhotoMetaReader.fromJson(sample)

        assertTrue(meta.fromJson)
        assertEquals("b001_i001", meta.id)
        assertEquals("batch_001/b001_i001.jpg", meta.path)
        assertEquals(96, meta.emotion)
        assertEquals(expectedTs, meta.timestampMs)
        assertEquals(30.25, meta.lat!!, 1e-9)
        assertEquals(120.15, meta.lon!!, 1e-9)
        assertTrue(meta.warnings.toString(), meta.warnings.isEmpty())
    }

    @Test
    fun `emotion 为 0 不能被当成缺失`() {
        assertEquals(0, PhotoMetaReader.fromJson("""{"emotion":0}""").emotion)
        // 文本数字也容忍
        assertEquals(50, PhotoMetaReader.fromJson("""{"emotion":"50"}""").emotion)
    }

    @Test
    fun `gps 全为 null 视为无定位 不告警也不回落 EXIF`() {
        val meta = PhotoMetaReader.fromJson(
            """{"id":"a","gps":{"lat":null,"lon":null}}""",
            fallbackLat = 31.0,
            fallbackLon = 121.0
        )

        assertTrue(meta.gpsFromJson)
        assertNull(meta.lat)
        assertNull(meta.lon)
        assertTrue(meta.warnings.toString(), meta.warnings.none { it.contains("gps") })
    }

    @Test
    fun `gps 字段缺失时回落 EXIF`() {
        val meta = PhotoMetaReader.fromJson("""{"id":"a"}""", fallbackLat = 31.0, fallbackLon = 121.0)

        assertFalse(meta.gpsFromJson)
        assertEquals(31.0, meta.lat!!, 1e-9)
        assertEquals(121.0, meta.lon!!, 1e-9)
    }

    @Test
    fun `gps 只给一半或越界时告警并回落`() {
        val half = PhotoMetaReader.fromJson(
            """{"gps":{"lat":30.25}}""",
            fallbackLat = 31.0,
            fallbackLon = 121.0
        )
        assertEquals(31.0, half.lat!!, 1e-9)
        assertTrue(half.warnings.any { it.contains("gps") })

        val outOfRange = PhotoMetaReader.fromJson("""{"gps":{"lat":999,"lon":999}}""")
        assertNull(outOfRange.lat)
        assertNull(outOfRange.lon)
        assertTrue(outOfRange.warnings.any { it.contains("gps") })
    }

    @Test
    fun `gps 扁平写法与嵌套写法等价`() {
        val flat = PhotoMetaReader.fromJson("""{"gps.lat":30.25,"gps.lon":120.15}""")
        val nested = PhotoMetaReader.fromJson("""{"gps":{"lat":30.25,"lon":120.15}}""")

        assertEquals(30.25, flat.lat!!, 1e-9)
        assertEquals(120.15, flat.lon!!, 1e-9)
        assertEquals(nested.lat, flat.lat)
        assertEquals(nested.lon, flat.lon)
    }

    @Test
    fun `timestamp 支持空格分隔 毫秒 秒 与带时区 ISO8601`() {
        assertEquals(
            expectedTs,
            PhotoMetaReader.fromJson("""{"timestamp":"2026-11-01 15:17:00"}""").timestampMs
        )
        assertEquals(
            1793495700000L,
            PhotoMetaReader.fromJson("""{"timestamp":"2026-11-01T09:15:00+08:00"}""").timestampMs
        )
        assertEquals(
            expectedTs,
            PhotoMetaReader.fromJson("""{"timestamp":$expectedTs}""").timestampMs
        )
        assertEquals(
            expectedTs,
            PhotoMetaReader.fromJson("""{"timestamp":${expectedTs / 1000}}""").timestampMs
        )
    }

    @Test
    fun `timestamp 缺失或非法时回落 EXIF 时间`() {
        assertEquals(expectedTs, PhotoMetaReader.fromJson("""{"id":"a"}""", expectedTs).timestampMs)

        val bad = PhotoMetaReader.fromJson("""{"timestamp":"not-a-time"}""", expectedTs)
        assertEquals(expectedTs, bad.timestampMs)
        assertTrue(bad.warnings.any { it.contains("timestamp") })

        val tiny = PhotoMetaReader.fromJson("""{"timestamp":123}""", expectedTs)
        assertEquals(expectedTs, tiny.timestampMs)
        assertTrue(tiny.warnings.any { it.contains("timestamp") })
    }

    @Test
    fun `缺 id 只告警 不拿媒体 id 顶替 photo_id`() {
        val meta = PhotoMetaReader.fromJson("""{"emotion":96}""")

        assertTrue(meta.fromJson)
        assertNull(meta.id)
        assertTrue(meta.warnings.any { it.contains("photo_id") })
        assertTrue(PhotoMetaReader.crossCheck(meta, "EEG_x.jpg", 334).any { it.contains("334") })
    }

    @Test
    fun `非 JSON 文本不崩 透传 fallback`() {
        val meta = PhotoMetaReader.fromJson("Exif_JPEG_420", expectedTs, 31.0, 121.0)

        assertFalse(meta.fromJson)
        assertEquals(expectedTs, meta.timestampMs)
        assertEquals(31.0, meta.lat!!, 1e-9)
        assertTrue(meta.warnings.any { it.contains("解析失败") })
    }

    @Test
    fun `媒体文件名带 EEG 前缀也能与业务 id 对上`() {
        val meta = PhotoMetaReader.fromJson(sample)

        // 落盘名 EEG_b001_i001.jpg → 去前缀后与 id 一致
        assertTrue(PhotoMetaReader.crossCheck(meta, "EEG_b001_i001.jpg", 334).isEmpty())
        // 不带前缀的同名文件也算一致
        assertTrue(PhotoMetaReader.crossCheck(meta, "b001_i001.jpg", 334).isEmpty())
        // 换成别的照片才告警
        assertTrue(
            PhotoMetaReader.crossCheck(meta, "EEG_b002_i009.jpg", 334)
                .any { it.contains("不一致") }
        )
    }

    @Test
    fun `未知字段与将来字段不影响解析`() {
        val meta = PhotoMetaReader.fromJson(
            """{"id":"a","schema_version":2,"future_field":{"x":1},"emotion":96}"""
        )

        assertTrue(meta.fromJson)
        assertEquals(2, meta.schemaVersion)
        assertEquals(96, meta.emotion)
    }

    @Test
    fun `带行注释与块注释的 JSON 仍可解析`() {
        val commented = """
            {
              "id": "b001_i001",        // 图片名称
              "path": "batch_001/b001_i001.jpg",   // 路径
              /* 情绪编码 */
              "emotion": 96,
              "timestamp": "2026-11-01 15:17:00",
              "gps": { "lat": null, "lon": null }
            }
        """.trimIndent()

        val meta = PhotoMetaReader.fromJson(commented)

        assertTrue(meta.fromJson)
        assertEquals("b001_i001", meta.id)
        assertEquals(96, meta.emotion)
        assertEquals(expectedTs, meta.timestampMs)
        assertTrue(meta.warnings.any { it.contains("注释") })
    }

    @Test
    fun `字符串里的双斜杠不会被当成注释`() {
        val meta = PhotoMetaReader.fromJson(
            """{"id":"a", "path":"http://host/b.jpg", "note":"a // b"}"""
        )

        assertEquals("http://host/b.jpg", meta.path)
    }
}
