package com.goolton.g520.core.eeg

import com.goolton.g520.core.model.EegState
import com.goolton.g520.core.model.LinkState

/** 点一下「开始采集 / 停止采集」应该执行的动作。 */
enum class EegToggleAction {
    /** 下发 `eeg_start`。需要 BLE 连接。 */
    START,

    /** 停止会话并落盘。**纯本地动作**，断线时也必须可用。 */
    STOP,

    /** 想开始但眼镜没连上，只能提示用户先连接。 */
    NEED_CONNECTION,
}

/**
 * 采集按钮的语义判定。
 *
 * 抽成纯函数而不是留在 `HomeActivity` 里，是因为这里出过一个只在真机上复现的问题：
 *
 * - 旧实现先判「是否已连接」，再决定开始还是停止。于是 BLE 掉线、而 EEG 状态
 *   还没跟着回落时，点「停止采集」会走进「请先连接眼镜」分支直接 return，
 *   表现为**按钮点了没有任何反应**，采集停不下来。
 * - 旧实现还用界面上那一帧 `lastState` 判断该开始还是该停止，与会话真实状态
 *   可能差一帧；一旦反向，点「停止」反而会重新开始。
 *
 * 现在规则只有两条：**在跑就停止（不看连接）；没跑才要求连接**。
 */
object EegControls {

    /**
     * 会话是否在跑。
     *
     * [EegState.Preparing] 也算在跑：此时已经绑好 UDP、正在等首包，
     * 用户点按钮的意图必然是「取消」而不是「再开始一次」。
     */
    fun isRunning(state: EegState): Boolean = when (state) {
        is EegState.Preparing,
        is EegState.Streaming,
        is EegState.Stalled,
        -> true
        else -> false
    }

    /** 按钮点击后的动作。停止永远优先于「是否连接」。 */
    fun action(state: EegState, link: LinkState): EegToggleAction = when {
        isRunning(state) -> EegToggleAction.STOP
        link is LinkState.Connected || link is LinkState.MediaReady -> EegToggleAction.START
        else -> EegToggleAction.NEED_CONNECTION
    }
}
