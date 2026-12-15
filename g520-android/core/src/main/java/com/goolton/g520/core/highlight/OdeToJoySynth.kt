package com.goolton.g520.core.highlight

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * 幻灯片配乐：《欢乐颂》主题（贝多芬第九交响曲第四乐章，1824）。
 *
 * ## 版权
 *
 * 旋律本身作于 1824 年，早已进入公有领域；受版权保护的是**具体录音**，
 * 而这里是用代码从音符表现场合成的，不涉及任何录音或改编版本的授权。
 *
 * ## 为什么是 32 拍
 *
 * 主题是 8 小节 × 4 拍 = 32 拍，且 **8 拍（2 小节）= 一张照片的停留时间**。
 * 于是 32 拍恰好等于 4 张照片，整段音乐的循环点永远落在小节线上：
 * 照片每换一张就踩一次小节重拍，音乐绕回去时也踩在小节线上。
 * 这一点必须成立，否则（例如给结尾加「留白」变成 34 拍）每循环一次相位就漂 2 拍，
 * 几轮之后照片切换会落在小节中间，听起来像音乐和人各走各的。
 *
 * ## 循环接缝
 *
 * 结尾最后一个音在第 32 拍处衰减到接近 0（有 60ms 释放），首拍从弱起开始，
 * 因此不需要交叉淡化。两次「回响」用**取模回绕**写入缓冲区，
 * 等于混响尾巴从结尾延续到开头，接缝处反而更连贯。
 */
object OdeToJoySynth {

    /** 22.05 kHz 对这种无高频内容的编曲足够。 */
    const val SAMPLE_RATE = 22_050

    const val BEATS_PER_BAR = 4
    const val BARS = 8

    /** 一张照片停留 = 2 小节 = 8 拍。 */
    const val SLIDE_BEATS = BEATS_PER_BAR * 2

    /** 整段 = 32 拍 = 4 张照片。 */
    const val TOTAL_BEATS = BARS * BEATS_PER_BAR

    /** 一个音符：MIDI 音高 + 起始拍 + 时值（拍）。 */
    data class Note(val midi: Int, val startBeat: Double, val beats: Double)

    /**
     * 主题旋律（C 大调，记谱音高 E5 起）。
     *
     * ```
     * 1: E E F G     2: G F E D     3: C C D E     4: E. D D
     * 5: E E F G     6: G F E D     7: C C D E     8: D. C C
     * ```
     */
    val MELODY: List<Note> = buildList {
        addAll(bar(0, 76, 76, 77, 79))
        addAll(bar(1, 79, 77, 76, 74))
        addAll(bar(2, 72, 72, 74, 76))
        add(Note(76, 12.0, 1.5)); add(Note(74, 13.5, 0.5)); add(Note(74, 14.0, 2.0))
        addAll(bar(4, 76, 76, 77, 79))
        addAll(bar(5, 79, 77, 76, 74))
        addAll(bar(6, 72, 72, 74, 76))
        add(Note(74, 28.0, 1.5)); add(Note(72, 29.5, 0.5)); add(Note(72, 30.0, 2.0))
    }

    /**
     * 低音：每小节一个根音，第 8 小节收成 G→C 的终止式。
     *
     * 只给根音、不给内声部：旋律本身已经足够清楚，加和弦容易糊在平板外放上。
     */
    val BASS: List<Note> = listOf(
        Note(48, 0.0, 4.0),    // C3
        Note(43, 4.0, 4.0),    // G2
        Note(48, 8.0, 4.0),
        Note(43, 12.0, 4.0),
        Note(48, 16.0, 4.0),
        Note(43, 20.0, 4.0),
        Note(48, 24.0, 4.0),
        Note(43, 28.0, 2.0),
        Note(48, 30.0, 2.0),
    )

    private fun bar(index: Int, vararg midi: Int): List<Note> =
        midi.mapIndexed { i, m -> Note(m, index * BEATS_PER_BAR + i.toDouble(), 1.0) }

    /** 旋律音色：基频 + 少量泛音，听感偏「八音盒 / 钢片琴」。 */
    private val MELODY_HARMONICS = doubleArrayOf(1.0, 0.32, 0.12, 0.05)

    /** 低音音色：基频 + 一点二次谐波，避免纯正弦听起来太「电子」。 */
    private val BASS_HARMONICS = doubleArrayOf(1.0, 0.25, 0.08)

    private const val ATTACK_SEC = 0.010
    private const val RELEASE_SEC = 0.060

    /** 归一化后的峰值：留 28% 余量给宿主侧的淡入 / 转场增益。 */
    private const val TARGET_PEAK = 0.72

    /** 两次回响（秒, 增益）。取模回绕，所以尾巴会接到开头。 */
    private val ECHO = listOf(0.085 to 0.20f, 0.170 to 0.09f)

    /**
     * 由幻灯片停留时间推出每拍时长。
     *
     * 4200ms 的停留 → 525ms/拍 → 114 BPM，接近原曲「不太快的进行曲」速度。
     */
    fun beatMsForSlideInterval(intervalMs: Long): Int {
        require(intervalMs > 0) { "intervalMs 必须为正：$intervalMs" }
        val beatMs = (intervalMs / SLIDE_BEATS).toInt()
        require(beatMs >= 120) { "停留时间过短，音乐会快到听不出旋律：${intervalMs}ms" }
        return beatMs
    }

    /** 一段音乐的时长；等于 [intervalMs] × 4，用于校验照片与音乐的相位。 */
    fun loopMs(beatMs: Int): Long = beatMs.toLong() * TOTAL_BEATS

    /**
     * 渲染整段可循环 PCM。
     *
     * @param beatMs 每拍毫秒数，通常由 [beatMsForSlideInterval] 得到
     */
    fun render(beatMs: Int, sampleRate: Int = SAMPLE_RATE): ShortArray {
        require(beatMs > 0) { "beatMs 必须为正：$beatMs" }
        require(sampleRate > 0) { "sampleRate 必须为正：$sampleRate" }

        val beatSec = beatMs / 1000.0
        val frames = (beatSec * TOTAL_BEATS * sampleRate).toInt()
        val mix = FloatArray(frames)

        MELODY.forEach { note ->
            mixVoice(mix, sampleRate, beatSec, note, gain = 0.62, MELODY_HARMONICS, octaveDown = 0.26)
        }
        BASS.forEach { note ->
            mixVoice(mix, sampleRate, beatSec, note, gain = 0.34, BASS_HARMONICS, octaveDown = 0.0)
        }
        addEcho(mix, sampleRate)
        normalize(mix, TARGET_PEAK)

        val out = ShortArray(frames)
        for (i in 0 until frames) out[i] = toPcm16(mix[i].toDouble())
        return out
    }

    /**
     * 把一个音符叠进 [mix]。
     *
     * @param octaveDown 低八度加倍的比例；0 表示不加。加倍能让平板小喇叭上更「厚」
     */
    private fun mixVoice(
        mix: FloatArray,
        sampleRate: Int,
        beatSec: Double,
        note: Note,
        gain: Double,
        harmonics: DoubleArray,
        octaveDown: Double,
    ) {
        val start = (note.startBeat * beatSec * sampleRate).toInt()
        val durSec = note.beats * beatSec
        val length = (durSec * sampleRate).toInt()
        if (start >= mix.size || length <= 0) return
        val count = min(length, mix.size - start)

        val freq = midiToHz(note.midi)
        val subFreq = freq / 2.0
        // 音越短，衰减越快；音越长，保留更多「持音」感
        val tau = (durSec * 0.55).coerceIn(0.18, 0.90)

        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate
            val attack = min(1.0, t / ATTACK_SEC)
            val decay = exp(-t / tau)
            val release = min(1.0, (durSec - t) / RELEASE_SEC).coerceAtLeast(0.0)
            val env = attack * decay * release
            if (env <= 0.0) continue

            var v = 0.0
            for (h in harmonics.indices) {
                val n = h + 1
                v += harmonics[h] * sin(2.0 * PI * freq * n * t)
            }
            if (octaveDown > 0.0) {
                v += octaveDown * sin(2.0 * PI * subFreq * t)
            }
            mix[start + i] += (gain * env * v).toFloat()
        }
    }

    /** 两次衰减回声；下标取模，让混响尾巴从结尾接到开头。 */
    private fun addEcho(mix: FloatArray, sampleRate: Int) {
        if (mix.isEmpty()) return
        val dry = mix.copyOf()
        for ((delaySec, g) in ECHO) {
            val d = (delaySec * sampleRate).toInt()
            if (d <= 0) continue
            for (i in dry.indices) {
                val j = (i - d + dry.size) % dry.size
                mix[i] += dry[j] * g
            }
        }
    }

    /** 峰值归一化：保证既够响又不削波，且与宿主的音量起伏叠加后仍安全。 */
    private fun normalize(mix: FloatArray, target: Double) {
        var peak = 0.0
        for (v in mix) {
            val a = abs(v.toDouble())
            if (a > peak) peak = a
        }
        if (peak <= 1e-9) return
        val scale = (target / peak).toFloat()
        for (i in mix.indices) mix[i] *= scale
    }

    internal fun midiToHz(midi: Int): Double = 440.0 * 2.0.pow((midi - 69) / 12.0)

    internal fun toPcm16(value: Double): Short {
        val scaled = value * Short.MAX_VALUE
        return scaled.coerceIn(-Short.MAX_VALUE.toDouble(), Short.MAX_VALUE.toDouble()).toInt().toShort()
    }

    /** 峰值（绝对值最大），单测用。 */
    internal fun peak(pcm: ShortArray): Int {
        var p = 0
        for (v in pcm) {
            val a = abs(v.toInt())
            if (a > p) p = a
        }
        return p
    }
}
