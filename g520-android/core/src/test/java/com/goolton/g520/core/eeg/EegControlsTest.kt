package com.goolton.g520.core.eeg

import com.goolton.g520.core.model.EegState
import com.goolton.g520.core.model.FailReason
import com.goolton.g520.core.model.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 采集按钮的语义。这里的每一条都对应真机上踩过或可能踩到的坑。
 */
class EegControlsTest {

    private val connected = LinkState.Connected("G520")
    private val mediaReady = LinkState.MediaReady("http://192.168.1.5:8080", "G520")

    @Test
    fun `在跑就算 running，Preparing 也算`() {
        assertTrue(EegControls.isRunning(EegState.Preparing))
        assertTrue(EegControls.isRunning(EegState.Streaming(10, 1_000)))
        assertTrue(EegControls.isRunning(EegState.Stalled(1_000)))
        assertFalse(EegControls.isRunning(EegState.Idle))
        assertFalse(EegControls.isRunning(EegState.Error("boom")))
    }

    /**
     * 回归点：**断线时也必须能停止**。
     *
     * 旧实现先判连接再判运行，BLE 掉线而 EEG 状态未回落时，
     * 点「停止采集」会走「请先连接眼镜」分支 return，表现为点击无反应。
     */
    @Test
    fun `会话在跑时无论连接与否都是停止`() {
        val running = listOf(
            EegState.Preparing,
            EegState.Streaming(10, 1_000),
            EegState.Stalled(1_000),
        )
        val links = listOf(
            connected,
            mediaReady,
            LinkState.Offline,
            LinkState.Scanning,
            LinkState.Connecting,
            LinkState.Failed(FailReason.PROTOCOL),
        )
        for (eeg in running) {
            for (link in links) {
                assertEquals(
                    "eeg=$eeg link=$link 必须是停止",
                    EegToggleAction.STOP,
                    EegControls.action(eeg, link),
                )
            }
        }
    }

    @Test
    fun `空闲且已连接才能开始`() {
        assertEquals(EegToggleAction.START, EegControls.action(EegState.Idle, connected))
        assertEquals(EegToggleAction.START, EegControls.action(EegState.Idle, mediaReady))
    }

    @Test
    fun `空闲但未连接时提示先连接`() {
        val links = listOf(
            LinkState.Offline,
            LinkState.Scanning,
            LinkState.Connecting,
            LinkState.Failed(FailReason.NOT_FOUND),
        )
        for (link in links) {
            assertEquals(
                "link=$link 应提示先连接",
                EegToggleAction.NEED_CONNECTION,
                EegControls.action(EegState.Idle, link),
            )
        }
    }

    /** 失败后仍然连着眼镜：按钮回到「开始采集」，点下去是重试。 */
    @Test
    fun `失败后已连接可以重试`() {
        assertEquals(
            EegToggleAction.START,
            EegControls.action(EegState.Error("10 秒内未收到数据包"), connected),
        )
        assertEquals(
            EegToggleAction.NEED_CONNECTION,
            EegControls.action(EegState.Error("10 秒内未收到数据包"), LinkState.Offline),
        )
    }
}
