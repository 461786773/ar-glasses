package com.goolton.g520.mvp

import com.goolton.g520.core.eeg.EegPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `EegPacket` 的 JSON 解析（2026-12-02 新格式）。
 *
 * 两类包交替到达：
 * - `{"type":"result",...}` 情绪结果，约 1 包/秒
 * - `{"type":"raw","rate":512,"samples":[...]}` 原始脑电，约 2 包/秒
 */
class EegPacketJsonTest {

    private fun parse(text: String): EegPacket.ParseResult {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return EegPacket.parse(bytes, bytes.size)
    }

    private fun ok(text: String): EegPacket.Packet {
        val result = parse(text)
        assertTrue("应解析成功，实际：$result", result is EegPacket.ParseResult.Ok)
        return (result as EegPacket.ParseResult.Ok).packet
    }

    private fun result(text: String): EegPacket.Packet.Result {
        val packet = ok(text)
        assertTrue("应为 result 包，实际：$packet", packet is EegPacket.Packet.Result)
        return packet as EegPacket.Packet.Result
    }

    private fun raw(text: String): EegPacket.Packet.Raw {
        val packet = ok(text)
        assertTrue("应为 raw 包，实际：$packet", packet is EegPacket.Packet.Raw)
        return packet as EegPacket.Packet.Raw
    }

    private fun rejected(text: String): String {
        val result = parse(text)
        assertTrue("应被拒绝，实际：$result", result is EegPacket.ParseResult.Rejected)
        return (result as EegPacket.ParseResult.Rejected).reason
    }

    // ---------- result ----------

    @Test
    fun `result 包完整字段都能解析`() {
        val p = result(
            """{"type":"result","seq":12,"tick":12000,"quality":2,"emotion":75,"confidence":80,"artifact":0,"valid":true}"""
        )
        assertEquals(12L, p.seq)
        assertEquals(12000L, p.tick)
        assertEquals(2, p.quality)
        assertEquals(75, p.emotion)
        assertEquals(80, p.confidence)
        assertEquals(0, p.artifact)
        assertTrue(p.valid)
    }

    @Test
    fun `result 无效包三字段为 null`() {
        val p = result(
            """{"type":"result","seq":13,"tick":13000,"quality":2,"emotion":null,"confidence":null,"artifact":null,"valid":false}"""
        )
        assertNull(p.emotion)
        assertNull(p.confidence)
        assertNull(p.artifact)
        assertFalse(p.valid)
        assertEquals(2, p.quality)
    }

    @Test
    fun `result 缺 valid 时按 emotion 是否给值推断`() {
        assertTrue(result("""{"type":"result","seq":1,"emotion":60}""").valid)
        assertFalse(result("""{"type":"result","seq":2}""").valid)
    }

    @Test
    fun `result 的 seq 与 tick 按无符号 32 位处理`() {
        val p = result("""{"type":"result","seq":4294967295,"tick":4294967290,"valid":true,"emotion":1}""")
        assertEquals(4294967295L, p.seq)
        assertEquals(4294967290L, p.tick)
    }

    @Test
    fun `result 缺 seq 与 tick 时为哨兵值`() {
        val p = result("""{"type":"result","valid":true,"emotion":50}""")
        assertEquals(EegPacket.SEQ_UNKNOWN, p.seq)
        assertEquals(-1L, p.tick)
    }

    @Test
    fun `result 日志文本含关键字段`() {
        val line = result("""{"type":"result","seq":5,"emotion":75,"confidence":80,"artifact":0,"valid":true}""")
            .toLogString()
        assertTrue(line, line.contains("emotion=75"))
        assertTrue(line, line.contains("confidence=80"))
        assertTrue(line, line.contains("valid=true"))
    }

    // ---------- raw ----------

    @Test
    fun `raw 包采样数组按顺序解析`() {
        val p = raw("""{"type":"raw","seq":100,"tick":12500,"rate":512,"samples":[12,35,1234]}""")
        assertEquals(100L, p.seq)
        assertEquals(12500L, p.tick)
        assertEquals(512, p.rate)
        // 整型原样取值，不做任何进制转换
        assertArrayEquals(intArrayOf(12, 35, 1234), p.samples)
    }

    @Test
    fun `raw 缺 rate 时用默认 512`() {
        assertEquals(EegPacket.DEFAULT_RATE, raw("""{"type":"raw","seq":1,"samples":[1,2]}""").rate)
    }

    @Test
    fun `raw 的 256 点整型包能完整解析`() {
        val values = (0 until 256).joinToString(",") { it.toString() }
        val p = raw("""{"type":"raw","seq":1,"rate":512,"samples":[$values]}""")
        assertEquals(256, p.samples.size)
        assertEquals(0, p.samples.first())
        assertEquals(255, p.samples.last())
    }

    @Test
    fun `raw 跳过非数值采样点`() {
        val p = raw("""{"type":"raw","seq":1,"rate":512,"samples":[1,"x",3]}""")
        assertArrayEquals(intArrayOf(1, 3), p.samples)
        assertTrue(p.raw, p.raw.contains("非数值"))
    }

    @Test
    fun `raw 缺 samples 被拒绝`() {
        val reason = rejected("""{"type":"raw","seq":1,"rate":512}""")
        assertTrue(reason, reason.contains("samples"))
    }

    @Test
    fun `raw 的 samples 为空被拒绝`() {
        val reason = rejected("""{"type":"raw","seq":1,"samples":[]}""")
        assertTrue(reason, reason.contains("samples"))
    }

    // ---------- 整型采样点：原样取值（真实抓包核实） ----------

    @Test
    fun `真实抓包报文按普通整数解析`() {
        // 取自 bci_raw_frames_20261203_150353.csv 的真实报文（节选前 12 点）
        val p = raw(
            """{"type":"raw","seq":10130,"tick":5062490,"rate":512,""" +
                """"samples":[2047,2047,2028,1960,1815,-2048,-2048,-2048,-2048,2047,1978,-1176]}"""
        )
        assertArrayEquals(
            intArrayOf(2047, 2047, 2028, 1960, 1815, -2048, -2048, -2048, -2048, 2047, 1978, -1176),
            p.samples
        )
    }

    @Test
    fun `回归 2047 不能被放大成 8263`() {
        // 曾经的缺陷：把 2047 当十六进制字面量 → 0x2047 = 8263，幅度放大约 4 倍
        val p = raw("""{"type":"raw","seq":1,"samples":[2047]}""")
        assertEquals(2047, p.samples.first())
    }

    @Test
    fun `回归 负值边界 -2048 不能被变成 -8264`() {
        val p = raw("""{"type":"raw","seq":1,"samples":[-2048]}""")
        assertEquals(-2048, p.samples.first())
    }

    @Test
    fun `12 位 ADC 全量程保持原值`() {
        val p = raw("""{"type":"raw","seq":1,"samples":[-2048,0,27,1024,2047]}""")
        assertArrayEquals(intArrayOf(-2048, 0, 27, 1024, 2047), p.samples)
    }

    @Test
    fun `无符号形态的负值仍归一为负数`() {
        // 若固件某天以 16 位无符号下发，0x8000 以上仍要还原成负数
        val p = raw("""{"type":"raw","seq":1,"samples":[65535,32768,32767]}""")
        assertArrayEquals(intArrayOf(-1, -32768, 32767), p.samples)
    }

    @Test
    fun `十六进制字符串形态仍兼容`() {
        val p = raw("""{"type":"raw","seq":1,"samples":["0xFFF8","0X7FFF","fff8"]}""")
        assertArrayEquals(intArrayOf(-8, 32767, -8), p.samples)
    }

    @Test
    fun `字符串超 16 位被跳过`() {
        val p = raw("""{"type":"raw","seq":1,"samples":["1FFFF","12"]}""")
        assertArrayEquals(intArrayOf(18), p.samples)
    }

    // ---------- 通用拒绝 ----------

    @Test
    fun `缺少 type 被拒绝并提示旧格式废弃`() {
        val reason = rejected("""{"eeg":21,"es":4}""")
        assertTrue(reason, reason.contains("type"))
        assertTrue(reason, reason.contains("废弃"))
    }

    @Test
    fun `未知 type 被拒绝并带上类型名`() {
        val reason = rejected("""{"type":"unknown_type","v":1}""")
        assertTrue(reason, reason.contains("unknown_type"))
    }

    @Test
    fun `非 JSON 被拒绝`() {
        assertTrue(rejected("hello").contains("JSON"))
    }

    @Test
    fun `二进制帧被拒绝且提示原因`() {
        val bytes = byteArrayOf(0xEC.toByte(), 0x45, 0x00, 0x01)
        val result = EegPacket.parse(bytes, bytes.size)
        assertTrue(result is EegPacket.ParseResult.Rejected)
        val reason = (result as EegPacket.ParseResult.Rejected).reason
        assertTrue(reason, reason.contains("EC 45") || reason.contains("二进制"))
    }

    @Test
    fun `空包被拒绝`() {
        assertTrue(EegPacket.parse(ByteArray(0), 0) is EegPacket.ParseResult.Rejected)
    }

    @Test
    fun `带空白与填零填充也能解析`() {
        val text = "  \u0000" + """{"type":"raw","seq":1,"samples":[7]}""" + "\u0000\u0000"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val parsed = EegPacket.parse(bytes, bytes.size)
        assertTrue("实际：$parsed", parsed is EegPacket.ParseResult.Ok)
        val packet = (parsed as EegPacket.ParseResult.Ok).packet as EegPacket.Packet.Raw
        assertEquals(7, packet.samples.first())
    }

    // ---------- 序号回绕 ----------

    @Test
    fun `序号回绕的前向差值正确`() {
        // 0xFFFFFFFE → 0x00000001：跨过 0 的 3 个序号
        val delta = EegPacket.seqDelta(1L, 0xFFFFFFFEL)
        assertEquals(3L, delta)
    }

    @Test
    fun `乱序旧包给出巨大差值`() {
        // 收到旧包：new < old，模运算后接近 2^32
        val delta = EegPacket.seqDelta(10L, 20L)
        assertTrue(delta.toString(), delta > Int.MAX_VALUE)
    }
}
