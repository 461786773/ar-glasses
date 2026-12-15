package com.goolton.g520.cast.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CastHandshakeTest {

    @Test
    fun `握手行格式固定`() {
        assertEquals("G520CAST 1 abc123\n", CastHandshake.requestLine("abc123"))
    }

    @Test
    fun `合法握手行取出 token`() {
        assertEquals("abc123", CastHandshake.parseRequest("G520CAST 1 abc123"))
        assertEquals("abc123", CastHandshake.parseRequest("  G520CAST 1 abc123  \r\n"))
    }

    @Test
    fun `版本不符拒绝`() {
        assertNull(CastHandshake.parseRequest("G520CAST 2 abc123"))
        assertNull(CastHandshake.parseRequest("G520CAST x abc123"))
    }

    @Test
    fun `魔术字不符拒绝`() {
        assertNull(CastHandshake.parseRequest("HELLO 1 abc123"))
    }

    @Test
    fun `token 为空或非 ASCII 拒绝`() {
        assertNull(CastHandshake.parseRequest("G520CAST 1 "))
        assertNull(CastHandshake.parseRequest("G520CAST 1 中文token"))
        assertNull(CastHandshake.parseRequest("G520CAST 1 abc\u0001def"))
    }

    @Test
    fun `server hello 解析`() {
        val hello = CastHandshake.parseHello("""{"w":1280,"h":720,"fps":30,"codec":"avc1"}""")!!
        assertEquals(1280, hello.width)
        assertEquals(720, hello.height)
        assertEquals(30, hello.fps)
        assertEquals("avc1", hello.codec)
    }

    @Test
    fun `server hello 缺尺寸或尺寸非法时拒绝`() {
        assertNull(CastHandshake.parseHello("""{"h":720}"""))
        assertNull(CastHandshake.parseHello("""{"w":0,"h":720}"""))
        assertNull(CastHandshake.parseHello("not json"))
    }

    @Test
    fun `server hello 缺 fps 时用默认 30`() {
        assertEquals(30, CastHandshake.parseHello("""{"w":1280,"h":720}""")!!.fps)
    }

    @Test
    fun `config 帧解出 base64 的 sps 与 pps`() {
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val json = """{"w":1280,"h":720,"fps":30,""" +
            """"sps":"${Base64.getEncoder().encodeToString(sps)}",""" +
            """"pps":"${Base64.getEncoder().encodeToString(pps)}"}"""

        val config = CastHandshake.parseConfig(json)!!
        assertEquals(1280, config.width)
        assertTrue(sps.contentEquals(config.sps))
        assertTrue(pps.contentEquals(config.pps))
    }

    @Test
    fun `config 缺 sps 时字段为 null 而不是失败`() {
        val config = CastHandshake.parseConfig("""{"w":1280,"h":720,"pps":"AAAA"}""")!!
        assertNull(config.sps)
    }

    @Test
    fun `config 里非法 base64 视为缺失`() {
        val config = CastHandshake.parseConfig("""{"w":1280,"h":720,"sps":"!!!","pps":"AAAA"}""")!!
        assertNull(config.sps)
    }

    @Test
    fun `config 尺寸为 0 拒绝`() {
        assertNull(CastHandshake.parseConfig("""{"w":0,"h":720,"sps":"AAAA"}"""))
    }
}
