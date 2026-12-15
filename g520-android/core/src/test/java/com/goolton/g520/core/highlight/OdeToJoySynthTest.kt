package com.goolton.g520.core.highlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OdeToJoySynthTest {

    @Test
    fun `melody matches the classic theme`() {
        // 第 1、2 小节：E E F G / G F E D
        assertEquals(listOf(76, 76, 77, 79), OdeToJoySynth.MELODY.take(4).map { it.midi })
        assertEquals(listOf(79, 77, 76, 74), OdeToJoySynth.MELODY.subList(4, 8).map { it.midi })
        // 第 3 小节：C C D E
        assertEquals(listOf(72, 72, 74, 76), OdeToJoySynth.MELODY.subList(8, 12).map { it.midi })
        // 第 4 小节是附点节奏：E(1.5) D(0.5) D(2)
        val bar4 = OdeToJoySynth.MELODY.subList(12, 15)
        assertEquals(listOf(76, 74, 74), bar4.map { it.midi })
        assertEquals(listOf(1.5, 0.5, 2.0), bar4.map { it.beats })
        // 末小节：D(1.5) C(0.5) C(2)，落在第 32 拍结束
        val last = OdeToJoySynth.MELODY.last()
        assertEquals(72, last.midi)
        assertEquals(32.0, last.startBeat + last.beats, 1e-9)
    }

    @Test
    fun `melody never runs past the loop`() {
        OdeToJoySynth.MELODY.forEach {
            assertTrue("${it.midi} 越界", it.startBeat >= 0.0)
            assertTrue("${it.midi} 越界", it.startBeat + it.beats <= 32.0 + 1e-9)
        }
        OdeToJoySynth.BASS.forEach {
            assertTrue(it.startBeat + it.beats <= 32.0 + 1e-9)
        }
    }

    @Test
    fun `loop is exactly four photos long`() {
        val beatMs = OdeToJoySynth.beatMsForSlideInterval(4_200)
        assertEquals(525, beatMs)
        assertEquals(4 * 4_200L, OdeToJoySynth.loopMs(beatMs))
        // 8 拍一张照片，32 拍正好 4 张，循环点永远落在小节线上
        assertEquals(0, OdeToJoySynth.TOTAL_BEATS % OdeToJoySynth.SLIDE_BEATS)
        assertEquals(4, OdeToJoySynth.TOTAL_BEATS / OdeToJoySynth.SLIDE_BEATS)
    }

    @Test
    fun `tempo is derived from the slide interval`() {
        assertEquals(1_050, OdeToJoySynth.beatMsForSlideInterval(8_400))
        assertEquals(262, OdeToJoySynth.beatMsForSlideInterval(2_100))
        // 默认 4.2 秒 → 114 BPM，与「不太快的进行曲」接近
        val bpm = 60_000.0 / OdeToJoySynth.beatMsForSlideInterval(4_200)
        assertEquals(114.3, bpm, 0.1)
    }

    @Test
    fun `slideshow too fast to sing is rejected`() {
        val e = runCatching { OdeToJoySynth.beatMsForSlideInterval(600) }.exceptionOrNull()
        assertTrue("$e", e is IllegalArgumentException)
    }

    @Test
    fun `length equals beats at the given sample rate`() {
        val pcm = OdeToJoySynth.render(beatMs = 250, sampleRate = 20_000)
        // 32 拍 × 0.25s × 20000 = 160000
        assertEquals(160_000, pcm.size)
    }

    @Test
    fun `audible and never clips`() {
        val pcm = OdeToJoySynth.render(beatMs = 525)
        val peak = OdeToJoySynth.peak(pcm)
        assertTrue("疑似静音：$peak", peak > Short.MAX_VALUE * 0.5)
        assertTrue("会削波：$peak", peak < Short.MAX_VALUE * 0.80)
    }

    @Test
    fun `loop seam is quiet on both sides`() {
        val pcm = OdeToJoySynth.render(beatMs = 525)
        val peak = OdeToJoySynth.peak(pcm).toDouble()
        assertTrue("首样本过大 ${pcm.first()}", abs(pcm.first().toInt()) < peak * 0.05)
        assertTrue("末样本过大 ${pcm.last()}", abs(pcm.last().toInt()) < peak * 0.05)
    }

    @Test
    fun `melody is much louder than the silence at the very end`() {
        val pcm = OdeToJoySynth.render(beatMs = 525)
        val head = rms(pcm, 0, pcm.size / 8)          // 前 4 拍：有旋律
        val tail = rms(pcm, pcm.size - pcm.size / 64, pcm.size)  // 最后半拍：已衰减
        assertTrue("开头没有声音：head=$head", head > 2000.0)
        assertTrue("结尾没有衰减：head=$head tail=$tail", tail < head * 0.5)
    }

    @Test
    fun `render is deterministic`() {
        val a = OdeToJoySynth.render(beatMs = 300, sampleRate = 16_000)
        val b = OdeToJoySynth.render(beatMs = 300, sampleRate = 16_000)
        assertTrue(a.contentEquals(b))
    }

    @Test
    fun `midi to hz matches equal temperament`() {
        assertEquals(440.0, OdeToJoySynth.midiToHz(69), 1e-9)
        assertEquals(880.0, OdeToJoySynth.midiToHz(81), 1e-9)
        assertEquals(261.6255653, OdeToJoySynth.midiToHz(60), 1e-6)
        assertEquals(783.990872, OdeToJoySynth.midiToHz(79), 1e-5)
    }

    @Test
    fun `pcm conversion clamps instead of wrapping`() {
        assertEquals(Short.MAX_VALUE.toInt(), OdeToJoySynth.toPcm16(5.0).toInt())
        assertEquals(-Short.MAX_VALUE.toInt(), OdeToJoySynth.toPcm16(-5.0).toInt())
        assertEquals(0, OdeToJoySynth.toPcm16(0.0).toInt())
    }

    @Test
    fun `rejects invalid arguments`() {
        assertTrue(runCatching { OdeToJoySynth.render(beatMs = 0) }.isFailure)
        assertTrue(runCatching { OdeToJoySynth.render(beatMs = 200, sampleRate = 0) }.isFailure)
        assertTrue(runCatching { OdeToJoySynth.beatMsForSlideInterval(0) }.isFailure)
    }

    private fun rms(pcm: ShortArray, from: Int, to: Int): Double {
        var sum = 0.0
        var n = 0
        for (i in from.coerceAtLeast(0) until to.coerceAtMost(pcm.size)) {
            val v = pcm[i].toDouble()
            sum += v * v
            n++
        }
        return if (n == 0) 0.0 else kotlin.math.sqrt(sum / n)
    }
}
