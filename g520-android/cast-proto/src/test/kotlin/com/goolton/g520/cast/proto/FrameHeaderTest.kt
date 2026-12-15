package com.goolton.g520.cast.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameHeaderTest {

    @Test
    fun `写出的帧头可以原样解析`() {
        val buf = ByteArray(FrameHeader.SIZE)
        FrameHeader.write(
            buf,
            type = FrameHeader.TYPE_VIDEO,
            flags = FrameHeader.FLAG_KEYFRAME,
            ptsMs = 123_456,
            size = 65_535
        )

        val header = FrameHeader.parse(buf)!!
        assertEquals(FrameHeader.TYPE_VIDEO, header.type)
        assertEquals(123_456L, header.ptsMs)
        assertEquals(65_535, header.size)
        assertTrue(header.isKeyframe)
    }

    @Test
    fun `大端序逐字节符合约定`() {
        val buf = ByteArray(FrameHeader.SIZE)
        FrameHeader.write(buf, FrameHeader.TYPE_CONFIG, 0, 0x01020304, 0x0000ABCD)

        // 偏移 0/1 是 type/flags，2-3 保留 0
        assertEquals(1, buf[0].toInt())
        assertEquals(0, buf[1].toInt())
        assertEquals(0, buf[2].toInt())
        assertEquals(0, buf[3].toInt())
        // ptsMs = 0x01020304
        assertEquals(1, buf[4].toInt())
        assertEquals(2, buf[5].toInt())
        assertEquals(3, buf[6].toInt())
        assertEquals(4, buf[7].toInt())
        // size = 0x0000ABCD
        assertEquals(0, buf[8].toInt())
        assertEquals(0, buf[9].toInt())
        assertEquals(0xAB, buf[10].toInt() and 0xFF)
        assertEquals(0xCD, buf[11].toInt() and 0xFF)
        // 尾部保留位为 0
        assertEquals(0, buf[12].toInt())
        assertEquals(0, buf[13].toInt())
        assertEquals(0, buf[14].toInt())
        assertEquals(0, buf[15].toInt())
    }

    @Test
    fun `非关键帧不带关键帧标志`() {
        val buf = ByteArray(FrameHeader.SIZE)
        FrameHeader.write(buf, FrameHeader.TYPE_VIDEO, 0, 1, 10)
        assertFalse(FrameHeader.parse(buf)!!.isKeyframe)
    }

    @Test
    fun `未知类型拒绝解析`() {
        val buf = ByteArray(FrameHeader.SIZE)
        FrameHeader.write(buf, 9, 0, 0, 0)
        assertNull(FrameHeader.parse(buf))
    }

    @Test
    fun `负载超过上限拒绝解析`() {
        val buf = ByteArray(FrameHeader.SIZE)
        FrameHeader.write(buf, FrameHeader.TYPE_VIDEO, 0, 0, FrameHeader.MAX_PAYLOAD + 1)
        assertNull(FrameHeader.parse(buf))
    }

    @Test
    fun `长度不足返回 null 而不是抛异常`() {
        assertNull(FrameHeader.parse(ByteArray(FrameHeader.SIZE - 1)))
    }

    @Test
    fun `end 帧可以解析`() {
        val buf = ByteArray(FrameHeader.SIZE)
        val payload = "bye".toByteArray()
        FrameHeader.write(buf, FrameHeader.TYPE_END, 0, 0, payload.size)
        val header = FrameHeader.parse(buf)!!
        assertEquals(FrameHeader.TYPE_END, header.type)
        assertEquals(3, header.size)
    }
}
