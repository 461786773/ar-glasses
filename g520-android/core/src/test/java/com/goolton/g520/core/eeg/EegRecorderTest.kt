package com.goolton.g520.core.eeg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [EegRecorder] 单测：落盘内容必须能被回放原样解析回来。
 *
 * 这是本功能最关键的不变量——录制与回放只要有一处不一致，
 * 用户就会看到「录完点回放，列表里有但播不出来」。
 */
class EegRecorderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun rawLine(seq: Long, tick: Long, rate: Int = 512): String =
        """{"type":"raw","seq":$seq,"tick":$tick,"rate":$rate,"samples":[1,2,3]}"""

    private fun resultLine(seq: Long, tick: Long, emotion: Int?): String =
        if (emotion == null) {
            """{"type":"result","seq":$seq,"tick":$tick,"quality":200,"valid":false}"""
        } else {
            """{"type":"result","seq":$seq,"tick":$tick,"quality":50,"emotion":$emotion,"valid":true}"""
        }

    /** 用真实解析器造包，保证写进去的就是线上会收到的形状。 */
    private fun packet(json: String): EegPacket.Packet =
        (EegPacket.parse(json.toByteArray()) as EegPacket.ParseResult.Ok).packet

    @Test
    fun `录制后能被回放解析器完整读回`() {
        val dir = temp.newFolder("recordings")
        val recorder = EegRecorder()
        val file = recorder.start(dir)
        assertNotNull(file)
        assertTrue(recorder.isRecording)

        recorder.record(packet(rawLine(10, 1_000)))
        recorder.record(packet(resultLine(5, 6_000, 42)))
        recorder.record(packet(rawLine(11, 20_000)))

        val saved = recorder.stop()
        assertNotNull(saved)
        assertFalse(recorder.isRecording)

        // 逐行用回放同一个解析器读，包类型与顺序都要一致
        val parsed = saved!!.readLines()
            .filter { it.isNotBlank() }
            .map { EegPacket.parse(it.toByteArray()) }
        assertEquals(3, parsed.size)

        val first = (parsed[0] as EegPacket.ParseResult.Ok).packet as EegPacket.Packet.Raw
        assertEquals(10L, first.seq)
        assertEquals(1_000L, first.tick)
        assertEquals(512, first.rate)

        val second = (parsed[1] as EegPacket.ParseResult.Ok).packet as EegPacket.Packet.Result
        assertEquals(42, second.emotion)
        assertTrue(second.valid)

        val third = (parsed[2] as EegPacket.ParseResult.Ok).packet as EegPacket.Packet.Raw
        assertEquals(11L, third.seq)
    }

    @Test
    fun `原样保存不重新序列化`() {
        // 带 recv/from 的历史格式也要一字不差地保留，回放才与线上等价
        val line = """{"recv":1796281433.08,"from":"192.168.14.168","type":"raw","seq":1,"tick":2,"rate":512,"samples":[7]}"""
        val dir = temp.newFolder("keep")
        val recorder = EegRecorder()
        recorder.start(dir)
        recorder.record(packet(line))
        // 再补一包把时长撑过 10 秒，否则会被短录制策略丢弃
        recorder.record(packet("""{"type":"raw","seq":2,"tick":20000,"rate":512,"samples":[8]}"""))
        val saved = recorder.stop()!!

        assertEquals(line, saved.readLines().first { it.isNotBlank() })
    }

    @Test
    fun `没有包的录制会被删除而不是留下一堆空文件`() {
        val dir = temp.newFolder("empty")
        val recorder = EegRecorder()
        val file = recorder.start(dir)
        assertNotNull(file)
        assertNull(recorder.stop())
        assertFalse("空文件应被删除", file!!.exists())
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun `重复 start 不会开第二个文件`() {
        val dir = temp.newFolder("twice")
        val recorder = EegRecorder()
        val first = recorder.start(dir)
        assertNotNull(first)
        assertNull("已在录制时应返回 null", recorder.start(dir))
        recorder.record(packet(rawLine(1, 1)))
        recorder.record(packet(rawLine(2, 30_000)))
        assertEquals(first, recorder.stop())
    }

    @Test
    fun `文件名符合回放列表的命名约定`() {
        val dir = temp.newFolder("name")
        val recorder = EegRecorder()
        val file = recorder.start(dir)!!
        recorder.record(packet(rawLine(1, 1)))
        recorder.record(packet(rawLine(2, 30_000)))
        recorder.stop()

        // rec_yyyyMMdd_HHmmss.jsonl —— EegRecordingStore.displayName 靠 \d{8}_\d{6} 转成可读时间
        assertTrue(
            "实际文件名：${file.name}",
            Regex("""^rec_\d{8}_\d{6}\.jsonl$""").matches(file.name)
        )
    }

    @Test
    fun `同秒内连续开两次不会覆盖前一个文件`() {
        val dir = temp.newFolder("dup")
        val recorder = EegRecorder()
        val a = recorder.start(dir)!!
        recorder.record(packet(rawLine(1, 1)))
        recorder.record(packet(rawLine(2, 30_000)))
        recorder.stop()

        val b = recorder.start(dir)!!
        recorder.record(packet(rawLine(3, 1)))
        recorder.record(packet(rawLine(4, 30_000)))
        recorder.stop()

        assertTrue("两个文件都应存在", a.exists() && b.exists())
        assertTrue("文件名应当不同", a.name != b.name)
    }

    @Test
    fun `未开始时 record 是空操作`() {
        val recorder = EegRecorder()
        // 不应抛异常，也不应创建任何文件
        recorder.record(packet(rawLine(1, 1)))
        assertNull(recorder.stop())
        assertFalse(recorder.isRecording)
    }

    @Test
    fun `写入的包数与收到的一致`() {
        val dir = temp.newFolder("count")
        val recorder = EegRecorder()
        recorder.start(dir)
        repeat(25) { index ->
            // 每包 1 秒，整体 24 秒，跨过 10 秒门槛
            recorder.record(packet(rawLine(index.toLong(), index * 1_000L)))
        }
        val saved = recorder.stop()!!
        // 25 条跨过了 FLUSH_EVERY 的阈值，验证 flush 之后不会丢行
        assertEquals(25, saved.readLines().count { it.isNotBlank() })
    }

    @Test
    fun `stop 之后再次 start 是干净的新一轮`() {
        val dir = temp.newFolder("reuse")
        val recorder = EegRecorder()
        recorder.start(dir)
        recorder.record(packet(rawLine(1, 1)))
        recorder.record(packet(rawLine(2, 30_000)))
        recorder.stop()

        val second = recorder.start(dir)!!
        recorder.record(packet(rawLine(9, 1)))
        recorder.record(packet(rawLine(10, 30_000)))
        val saved = recorder.stop()!!

        assertEquals(second, saved)
        assertEquals("新一轮只应有 2 行", 2, saved.readLines().count { it.isNotBlank() })
    }

    // ---------- 保留策略（用户 2026-12-09 决定） ----------

    @Test
    fun `短于十秒的录制被丢弃`() {
        val dir = temp.newFolder("short")
        val recorder = EegRecorder()
        val file = recorder.start(dir)!!
        // 只有 3 秒：误连一下就断，不该留下
        recorder.record(packet(rawLine(1, 1_000)))
        recorder.record(packet(rawLine(2, 4_000)))

        assertNull(recorder.stop())
        assertFalse("短录制应被删除", file.exists())
    }

    @Test
    fun `刚好十秒的录制会被保留`() {
        val dir = temp.newFolder("exact")
        val recorder = EegRecorder()
        recorder.start(dir)
        recorder.record(packet(rawLine(1, 1_000)))
        recorder.record(packet(rawLine(2, 11_000)))

        // 边界取「>= 10 秒」，否则用户看到的时长与是否保留对不上
        assertNotNull(recorder.stop())
    }

    @Test
    fun `超出二十段时删除最旧的自动录制`() {
        val dir = temp.newFolder("prune")
        // 先放一个导入的文件：它是用户数据，任何情况下都不能被清理
        val imported = File(dir, "bci_20260101_000000.jsonl")
        imported.writeText(rawLine(1, 1) + "\n")

        repeat(22) { index ->
            val recorder = EegRecorder()
            recorder.start(dir)
            recorder.record(packet(rawLine(1, index * 1_000L)))
            recorder.record(packet(rawLine(2, index * 1_000L + 30_000L)))
            recorder.stop()
        }

        val auto = dir.listFiles()!!.filter { it.name.startsWith("rec_") }
        assertEquals("自动录制应保留 20 段", 20, auto.size)
        assertTrue("导入的文件不能被删", imported.exists())
    }

    @Test
    fun `少于二十段时不删除任何录制`() {
        val dir = temp.newFolder("keepall")
        repeat(3) {
            val recorder = EegRecorder()
            recorder.start(dir)
            recorder.record(packet(rawLine(1, 1)))
            recorder.record(packet(rawLine(2, 30_000)))
            recorder.stop()
        }
        assertEquals(3, dir.listFiles()!!.count { it.name.startsWith("rec_") })
    }
}
