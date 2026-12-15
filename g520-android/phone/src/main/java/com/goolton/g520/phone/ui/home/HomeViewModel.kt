package com.goolton.g520.phone.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.goolton.g520.core.model.EegState
import com.goolton.g520.core.model.LinkState
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.phone.G520App
import com.goolton.g520.phone.data.AppContainer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

data class HomeUiState(
    val link: LinkState = LinkState.Offline,
    val eeg: EegState = EegState.Idle,
    val latestEeg: Float? = null,
    val latestEmotion: Int? = null,
    val emotionDelta: Int? = null,
    /** 当前情绪是否仍然有效（最近 3 秒内有 valid=true 的包）。 */
    val emotionFresh: Boolean = false,
    val photos: List<PhotoItem> = emptyList(),
    val sampleRate: Int = 512,
    /** 是否处于「数据回放」：波形与情绪来自本地录制文件，不经过 BLE / UDP。 */
    val demo: Boolean = false,
    /** 正在回放的录制名；非回放状态为 null。 */
    val replayName: String? = null
)

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    val container: AppContainer = (app as G520App).container

    /** 录制回放（见 [com.goolton.g520.core.eeg.EegReplay]），用于无眼镜时回看历史采集。 */
    private val replay = com.goolton.g520.core.eeg.EegReplay(app, container.eeg)

    /** 回放是否正在跑；界面据此把「开始采集」按钮切到「退出回放」。 */
    val isReplaying: Boolean get() = replay.isRunning

    /** 正在回放的录制；空闲时为 null。 */
    val currentRecording: com.goolton.g520.core.eeg.EegRecording? get() = replay.current

    /** 可选录制清单（内置样本 + 已导入的文件）。扫描文件有 IO，需在后台线程调用。 */
    fun recordings(): List<com.goolton.g520.core.eeg.EegRecording> = replay.recordings()

    /**
     * 开始回放某一段录制。
     *
     * 回放与真实连接是互斥的——两路数据源会写同一个环形缓冲，也会争同一个
     * `EegState`。所以开始前先停掉 EEG 会话并断开眼镜；结束后回到
     * 未连接状态，由用户重新连接。
     *
     * @return true 表示已开始播放（文件缺失或没有可用包时返回 false）。
     */
    fun startReplay(
        recording: com.goolton.g520.core.eeg.EegRecording
    ): Boolean {
        if (replay.isRunning) replay.stop()
        // 先切走真实链路：eeg.stop() 会下发 eeg_stop，断开后眼镜不再推流
        container.eeg.stop()
        if (container.link.state.value !is LinkState.Offline) {
            container.link.disconnect()
        }
        return replay.start(recording)
    }

    /** 选中的是当前这段时，等价于「重播」。 */
    fun restartReplay(): Boolean {
        val current = replay.current ?: return false
        return startReplay(current)
    }

    /** 退出回放，回到真实连接。 */
    fun exitDemo() = replay.stop()

    /**
     * 状态流**不含**时钟。D21：每秒 ticker 不得触发整页重绘，
     * 否则连接卡片每分钟会被 `setBackgroundResource` 60 次。
     */
    val uiState = combine(
        container.link.state,
        container.eeg.state,
        container.photos.photos,
        replay.running
    ) { link, eeg, photos, demo ->
        HomeUiState(
            link = link,
            eeg = eeg,
            latestEeg = container.eeg.latestEeg,
            latestEmotion = container.eeg.latestEmotion,
            emotionDelta = container.eeg.emotionDelta(),
            emotionFresh = container.eeg.isEmotionFresh(),
            photos = photos,
            sampleRate = container.eeg.sampleRate,
            demo = demo,
            replayName = replay.current?.name
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    /** 独立的秒级时钟，只供「X 秒前更新」这类文本使用。 */
    val ticker: StateFlow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(1_000)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), System.currentTimeMillis())

    fun startScan() = container.link.startScan()

    fun cancelScan() = container.link.cancelScan()

    fun disconnect() {
        container.eeg.stop()
        container.link.disconnect()
    }

    fun startEeg() = container.eeg.start()

    fun stopEeg() = container.eeg.stop()

    /**
     * D19：首页刷新 = 重启 EEG 会话 + 拉取照片。
     *
     * 曲线停住或首包迟迟不到时，用户点刷新即可恢复，不必断开重连。
     */
    fun refresh() {
        container.eeg.stop()
        container.eeg.start()
        container.photos.refresh()
    }

    fun refreshPhotos() = container.photos.refresh()

    fun reloadPhotos() = container.photos.reload()
}
