package com.goolton.g520.phone.ui.highlight

import android.animation.ValueAnimator
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import com.goolton.g520.core.highlight.OdeToJoySynth

/**
 * 幻灯片配乐播放器。
 *
 * ## 音源
 *
 * 用 [OdeToJoySynth] 现场合成《欢乐颂》主题，**不需要任何音频素材**。
 * 旋律作于 1824 年，属公有领域；这里是自己从音符表合成的，不涉及任何录音版权。
 * 若以后要换成正式录音，需另行确认该录音的授权，并且要自己做循环淡入淡出。
 *
 * ## 音乐与照片的对齐
 *
 * [beatMs] 由幻灯片停留时间推导（8 拍 = 一张照片），因此整段 32 拍正好是 4 张照片，
 * 循环点永远落在小节线上。改停留时间时速度会跟着变，不需要手动调 BPM。
 *
 * ## 「切换时播放音乐」怎么实现
 *
 * 音乐是**一直循环**的，但平时压在 45% 音量（只是背景的空气感），
 * 每次切图由 [swell] 把音量推到 100% 再回落到 45%。用户听到的就是
 * 「换照片的时候音乐响起来了」，而不会在每张之间被硬切静音。
 *
 * 这样做的原因：真正在每次切换时起停一段音乐，必然带来起播延迟和断点，
 * 听起来像卡带；用音量起伏则完全无缝，且切图多快都不会糊成一团。
 *
 * ## 音频焦点
 *
 * 播放期间持有 [AudioManager.AUDIOFOCUS_GAIN]，被来电等打断时自动暂停，
 * 被打断结束后自动恢复（用户主动暂停的不会自动恢复）。
 */
class MusicPlayer(
    private val context: Context,
    /** 每拍毫秒数，由幻灯片停留时间推导，见 [OdeToJoySynth.beatMsForSlideInterval]。 */
    private val beatMs: Int,
) {

    private val main = Handler(Looper.getMainLooper())
    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var ramp: ValueAnimator? = null

    /** 用户意图：是否应该出声。被打断时它保持 true，用于判断要不要自动恢复。 */
    private var wantPlaying = false

    /** 当前增益；静音时仍保留数值，取消静音时从这里接着走。 */
    private var gain = 0f

    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    /** 开始播放（进入页面时调用）。重复调用无副作用。 */
    fun start() {
        wantPlaying = true
        val t = ensureTrack() ?: return
        if (!requestFocus()) return
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching { t.play() }
        }
        rampTo(BASE_GAIN, RAMP_IN_MS)
    }

    /** 暂停但不释放：页面进后台、或用户点了暂停。 */
    fun pause() {
        wantPlaying = false
        rampTo(0f, RAMP_OUT_MS) {
            runCatching {
                track?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() }
            }
        }
    }

    /** 恢复：页面回到前台、或用户点了继续。 */
    fun resume() {
        wantPlaying = true
        val t = ensureTrack() ?: return
        if (!requestFocus()) return
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching { t.play() }
        }
        rampTo(BASE_GAIN, RAMP_IN_MS)
    }

    /**
     * 切图时把音乐推上来：快速推到满，再缓慢回落。
     *
     * 静音/暂停状态下不做任何事——否则用户关掉音乐后还能听见声响。
     */
    fun swell() {
        if (!wantPlaying) return
        if (track == null) return
        rampTo(PEAK_GAIN, RAMP_UP_MS) {
            rampTo(BASE_GAIN, RAMP_DOWN_MS)
        }
    }

    /** 退出页面时释放；释放后不可再次 start，需要新建实例。 */
    fun release() {
        wantPlaying = false
        ramp?.cancel()
        ramp = null
        runCatching {
            track?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                it.release()
            }
        }
        track = null
        abandonFocus()
    }

    /** 只创建一次；创建失败（无音频设备）返回 null，整个功能静默降级。 */
    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        val pcm = OdeToJoySynth.render(beatMs)
        val minBytes = runCatching {
            AudioTrack.getMinBufferSize(
                OdeToJoySynth.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }.getOrDefault(0)
        val bufferBytes = maxOf(pcm.size * 2, minBytes)

        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OdeToJoySynth.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bufferBytes)
                .build()
        }.getOrNull() ?: return null

        val written = runCatching { created.write(pcm, 0, pcm.size) }.getOrDefault(-1)
        if (written <= 0) {
            runCatching { created.release() }
            return null
        }
        runCatching { created.setLoopPoints(0, pcm.size, -1) }
        runCatching { created.setVolume(0f) }
        track = created
        return created
    }

    /** @return 是否拿到焦点 */
    private fun requestFocus(): Boolean {
        val am = audioManager ?: return true
        focusRequest?.let { return am.requestAudioFocus(it) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                // 永久失去焦点（另一个播放器开始放音乐）：停止且不自动恢复
                AudioManager.AUDIOFOCUS_LOSS -> {
                    wantPlaying = false
                    main.post { pauseInternalForLoss() }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    main.post { duckOrPause() }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    main.post {
                        if (wantPlaying) {
                            // 被打断期间 track 可能已被 pause，恢复时要重新 play
                            runCatching {
                                track?.let {
                                    if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play()
                                }
                            }
                            rampTo(BASE_GAIN, RAMP_IN_MS)
                        }
                    }
                }
            }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(listener)
            .setWillPauseWhenDucked(true)
            .build()
        focusRequest = request
        return runCatching { am.requestAudioFocus(request) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /**
     * 被来电/导航播报打断：先静音再暂停。
     *
     * 不改变 `wantPlaying`——被打断不是用户意图，[AudioManager.AUDIOFOCUS_GAIN]
     * 回来时要自动续上。
     */
    private fun duckOrPause() {
        ramp?.cancel()
        gain = 0f
        runCatching {
            track?.let {
                it.setVolume(0f)
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
            }
        }
    }

    private fun pauseInternalForLoss() {
        // 不改变 wantPlaying：被打断不是用户意图
        ramp?.cancel()
        runCatching {
            track?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() }
        }
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    /** 线性渐变到目标增益；静音时目标恒为 0。 */
    private fun rampTo(target: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
        val t = track
        if (t == null) {
            onEnd?.invoke()
            return
        }
        ramp?.cancel()
        val goal = target
        if (durationMs <= 0L || gain == goal) {
            gain = goal
            runCatching { t.setVolume(goal) }
            onEnd?.invoke()
            return
        }
        val from = gain
        ramp = ValueAnimator.ofFloat(from, goal).apply {
            duration = durationMs
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                gain = v
                runCatching { t.setVolume(v) }
            }
            // 用 Handler 保证 onEnd 在主线程，且动画被 cancel 时不触发
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!cancelled) onEnd?.invoke()
                }
            })
            start()
        }
    }

    private companion object {
        /** 平时压得很低，只留「空气感」；切图时才推到满。 */
        const val BASE_GAIN = 0.45f
        const val PEAK_GAIN = 1.0f
        const val RAMP_IN_MS = 900L
        const val RAMP_OUT_MS = 400L
        const val RAMP_UP_MS = 260L
        const val RAMP_DOWN_MS = 1_400L
    }
}
