package com.me.ubox.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * TV 投屏接收偏好 (设置页 → 界面 → TV 投屏接收).
 *
 * 默认开启, 与原先行为一致: TV 模式 (遥控器) 且 App 在前台时启动 DlnaRenderer,
 * 允许局域网内其他设备把视频投到本机. 关闭后停止接收并结束正在进行的投屏播放.
 */
object CastPrefs {

    private const val KEY_RECEIVER_ENABLED = "cast_receiver_enabled"

    private val _receiverEnabled = MutableStateFlow(true)
    val receiverEnabled: StateFlow<Boolean> = _receiverEnabled.asStateFlow()

    fun load() {
        _receiverEnabled.value = Ctx.prefs.getBoolean(KEY_RECEIVER_ENABLED, true)
    }

    fun setReceiverEnabled(v: Boolean) {
        _receiverEnabled.value = v
        Ctx.prefs.edit().putBoolean(KEY_RECEIVER_ENABLED, v).apply()
    }
}
