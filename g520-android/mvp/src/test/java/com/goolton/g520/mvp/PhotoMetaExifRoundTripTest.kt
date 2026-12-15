package com.goolton.g520.mvp

import com.goolton.g520.core.media.PhotoMeta
import com.goolton.g520.core.media.PhotoMetaReader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 端到端验证：EXIF `ImageDescription` 里的字节被 androidx ExifInterface 读回，再交给 [PhotoMetaReader]。
 *
 * 两张样本 JPEG 由脚本离线写入 APP1/IFD0（8×8 合法图片，几十到几百字节），
 * 所以这里覆盖的是"真实 EXIF 编码 → 解析"的完整链路，而不是只测纯函数。
 */
class PhotoMetaExifRoundTripTest {

    /** ImageDescription = 业务 JSON，DateTimeOriginal = 2026:12:01 13:43:48。 */
    private val withJsonJpeg = Base64.getDecoder().decode(
        "/9j/4QDSRXhpZgAASUkqAAgAAAACAA4BAgCPAAAAJgAAADIBAgATAAAAtgAAAAAAAAB7ImlkIjogImIw" +
            "MDFfaTAwMSIsICJwYXRoIjogImJhdGNoXzAwMS9iMDAxX2kwMDEuanBnIiwgImVtb3Rpb24iOiA5Niwg" +
            "InRpbWVzdGFtcCI6ICIyMDI2LTExLTAxIDE1OjE3OjAwIiwgImdwcyI6IHsibGF0IjogMzAuMjUsICJs" +
            "b24iOiAxMjAuMTV9fQAyMDI2OjEyOjAxIDEzOjQzOjQ4AP/gABBKRklGAAEBAAABAAEAAP/bAEMACgcH" +
            "CAcGCggICAsKCgsOGBAODQ0OHRUWERgjHyUkIh8iISYrNy8mKTQpISIwQTE0OTs+Pj4lLkRJQzxINz0+" +
            "O//bAEMBCgsLDg0OHBAQHDsoIig7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7" +
            "Ozs7Ozs7Ozs7O//AABEIAAgACAMBIgACEQEDEQH/xAAfAAABBQEBAQEBAQAAAAAAAAAAAQIDBAUGBwgJ" +
            "Cgv/xAC1EAACAQMDAgQDBQUEBAAAAX0BAgMABBEFEiExQQYTUWEHInEUMoGRoQgjQrHBFVLR8CQzYnKC" +
            "CQoWFxgZGiUmJygpKjQ1Njc4OTpDREVGR0hJSlNUVVZXWFlaY2RlZmdoaWpzdHV2d3h5eoOEhYaHiImK" +
            "kpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4eLj5OXm5+jp6vHy8/T1" +
            "9vf4+fr/xAAfAQADAQEBAQEBAQEBAAAAAAAAAQIDBAUGBwgJCgv/xAC1EQACAQIEBAMEBwUEBAABAncA" +
            "AQIDEQQFITEGEkFRB2FxEyIygQgUQpGhscEJIzNS8BVictEKFiQ04SXxFxgZGiYnKCkqNTY3ODk6Q0RF" +
            "RkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqCg4SFhoeIiYqSk5SVlpeYmZqio6Slpqeoqaqys7S1" +
            "tre4ubrCw8TFxsfIycrS09TV1tfY2dri4+Tl5ufo6ery8/T19vf4+fr/2gAMAwEAAhEDEQA/AJqKKK6j" +
            "lP/Z"
    )

    /** ImageDescription = Exif_JPEG_420（固件默认值），DateTimeOriginal 同上。 */
    private val noJsonJpeg = Base64.getDecoder().decode(
        "/9j/4QBQRXhpZgAASUkqAAgAAAACAA4BAgANAAAAJgAAADIBAgATAAAANAAAAAAAAABFeGlmX0pQRUdf" +
            "NDIwADIwMjY6MTI6MDEgMTM6NDM6NDgA/+AAEEpGSUYAAQEAAAEAAQAA/9sAQwAKBwcIBwYKCAgICwoK" +
            "Cw4YEA4NDQ4dFRYRGCMfJSQiHyIhJis3LyYpNCkhIjBBMTQ5Oz4+PiUuRElDPEg3PT47/9sAQwEKCwsO" +
            "DQ4cEBAcOygiKDs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7" +
            "/8AAEQgACAAIAwEiAAIRAQMRAf/EAB8AAAEFAQEBAQEBAAAAAAAAAAABAgMEBQYHCAkKC//EALUQAAIB" +
            "AwQCBAMFBQQEAAABfQECAwAEEQUSITFBBhNRYQcicRQygZGhCCNCscEVUtHwJDNicoIJChYXGBkaJSYn" +
            "KCkqNDU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6g4SFhoeIiYqSk5SVlpeYmZqi" +
            "o6Slpqeoqaqys7S1tre4ubrCw8TFxsfIycrS09TV1tfY2drh4uPk5ebn6Onq8fLz9PX29/j5+v/EAB8B" +
            "AAMBAQEBAQEBAQEAAAAAAAABAgMEBQYHCAkKC//EALURAAIBAgQEAwQHBQQEAAECdwABAgMRBAUhMQYS" +
            "QVEHYXETIjKBCBRCkaGxwQkjM1LwFWJy0QoWJDThJfEXGBkaJicoKSo1Njc4OTpDREVGR0hJSlNUVVZX" +
            "WFlaY2RlZmdoaWpzdHV2d3h5eoKDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXG" +
            "x8jJytLT1NXW19jZ2uLj5OXm5+jp6vLz9PX29/j5+v/aAAwDAQACEQMRAD8AmooorqOU/9k="
    )

    private fun writeTemp(bytes: ByteArray, suffix: String = ".jpg"): File =
        File.createTempFile("g520-meta-", suffix).apply { writeBytes(bytes) }

    @Test
    fun `EXIF 里的业务 JSON 能完整读回`() {
        val file = writeTemp(withJsonJpeg)
        try {
            val meta = PhotoMetaReader.read(file).getOrThrow()

            assertTrue(meta.warnings.toString(), meta.fromJson)
            assertEquals("b001_i001", meta.id)
            assertEquals("batch_001/b001_i001.jpg", meta.path)
            assertEquals(96, meta.emotion)
            assertEquals(30.25, meta.lat!!, 1e-9)
            assertEquals(120.15, meta.lon!!, 1e-9)

            // timestamp 不带时区，按本机时区解释
            val expected = LocalDateTime.of(2026, 11, 1, 15, 17, 0)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertEquals(expected, meta.timestampMs)

            assertTrue(PhotoMetaReader.crossCheck(meta, "EEG_b001_i001.jpg", 334).isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `ImageDescription 是固件默认值时降级为 EXIF 时间`() {
        val file = writeTemp(noJsonJpeg)
        try {
            val meta = PhotoMetaReader.read(file).getOrThrow()

            assertFalse(meta.fromJson)
            assertNull(meta.id)
            assertNull(meta.emotion)
            assertTrue(meta.warnings.any { it.contains("未找到业务 JSON") })

            val expected = LocalDateTime.of(2026, 12, 1, 13, 43, 48)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertEquals(expected, meta.timestampMs)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `截断的 JPEG 判为结构损坏`() {
        val file = writeTemp(withJsonJpeg.copyOf(withJsonJpeg.size - 2))
        try {
            val result = PhotoMetaReader.read(file)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("结构不完整"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `sidecar 落盘可回读且带缩进`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "g520-sidecar-${System.nanoTime()}")
        dir.mkdirs()
        val photo = File(dir, "b001_i001.jpg").apply { writeBytes(withJsonJpeg) }
        try {
            val meta = PhotoMetaReader.read(photo).getOrThrow()
            val sidecar = PhotoMetaReader.writeSidecar(photo, meta, mediaId = 334)
            val text = sidecar.readText()

            assertEquals("b001_i001.json", sidecar.name)
            assertTrue(text.contains("\"fromJson\": true"))
            assertTrue(text.contains("\"photo_id\": \"b001_i001\""))
            assertTrue("应带 media_id：$text", text.contains("\"media_id\": 334"))
            assertTrue("应带 2 空格缩进：$text", text.contains("\n  \"file\""))
            assertTrue(text.contains("\"emotion\": 96"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
