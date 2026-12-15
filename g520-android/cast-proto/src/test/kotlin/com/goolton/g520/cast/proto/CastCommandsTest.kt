package com.goolton.g520.cast.proto

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastCommandsTest {

    @Test
    fun `cast_start 字段齐全`() {
        val json = CastCommands.start(
            requestId = "req-1",
            token = "tok",
            maxWidth = 1280,
            maxHeight = 720,
            fps = 30,
            preset = CastCommands.PRESET_720P
        )
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals("cast_start", obj["cmd"].asString)
        assertEquals("req-1", obj["request_id"].asString)
        assertEquals("tok", obj["token"].asString)
        assertEquals(CastCommands.DEFAULT_PORT, obj["port"].asInt)
        assertEquals(1280, obj["max_width"].asInt)
        assertEquals(720, obj["max_height"].asInt)
        assertEquals(30, obj["fps"].asInt)
        assertEquals("720p", obj["preset"].asString)
    }

    @Test
    fun `cast_stop 带 session_id`() {
        val obj = JsonParser.parseString(CastCommands.stop("req-2", "sess-1")).asJsonObject
        assertEquals("cast_stop", obj["cmd"].asString)
        assertEquals("sess-1", obj["session_id"].asString)
    }

    @Test
    fun `cast_req_idr 与 ping 只有必要字段`() {
        val idr = JsonParser.parseString(CastCommands.requestIdr("r", "s")).asJsonObject
        assertEquals("cast_req_idr", idr["cmd"].asString)
        assertTrue(idr.has("session_id"))

        val ping = JsonParser.parseString(CastCommands.ping("r")).asJsonObject
        assertEquals("cast_ping", ping["cmd"].asString)
        assertEquals("r", ping["request_id"].asString)
    }

    @Test
    fun `解析 cast_status`() {
        val msg = CastCommands.parseInbound(
            """{"event":"cast_status","request_id":"r1","session_id":"s1",""" +
                """"state":"LISTENING","port":8090,"w":1280,"h":720,"fps":30}"""
        ) as CastCommands.Inbound.Status

        assertEquals("s1", msg.sessionId)
        assertEquals(CastCommands.STATE_LISTENING, msg.state)
        assertEquals(8090, msg.port)
        assertEquals(1280, msg.width)
        assertEquals(720, msg.height)
        assertEquals(30, msg.fps)
    }

    @Test
    fun `cast_status 缺 port 时回退默认端口`() {
        val msg = CastCommands.parseInbound(
            """{"event":"cast_status","state":"LISTENING","w":1280,"h":720}"""
        ) as CastCommands.Inbound.Status
        assertEquals(CastCommands.DEFAULT_PORT, msg.port)
        assertEquals(30, msg.fps)
    }

    @Test
    fun `cast_status 携带 ip`() {
        val msg = CastCommands.parseInbound(
            """{"event":"cast_status","state":"LISTENING","port":8090,"ip":"192.168.1.23"}"""
        ) as CastCommands.Inbound.Status
        assertEquals("192.168.1.23", msg.ip)
    }

    @Test
    fun `cast_status 缺 ip 时为 null（回退数据线用）`() {
        val msg = CastCommands.parseInbound(
            """{"event":"cast_status","state":"LISTENING","port":8090}"""
        ) as CastCommands.Inbound.Status
        assertNull(msg.ip)
    }

    @Test
    fun `解析 cast_event`() {
        val msg = CastCommands.parseInbound(
            """{"event":"viewer_joined","session_id":"s1"}"""
        ) as CastCommands.Inbound.Event
        assertEquals(CastCommands.EVENT_VIEWER_JOINED, msg.event)
        assertEquals("s1", msg.sessionId)
    }

    @Test
    fun `解析 cast_error 并保留错误码`() {
        val msg = CastCommands.parseInbound(
            """{"event":"cast_error","request_id":"r1","code":"CAST_4502","message":"encoder"}"""
        ) as CastCommands.Inbound.Failure
        assertEquals("CAST_4502", msg.code)
        assertEquals("encoder", msg.message)
    }

    @Test
    fun `未知结构返回 null`() {
        assertNull(CastCommands.parseInbound("not json"))
        assertNull(CastCommands.parseInbound("""{"foo":1}"""))
        assertNull(CastCommands.parseInbound("""{"state":123}"""))
    }
}
