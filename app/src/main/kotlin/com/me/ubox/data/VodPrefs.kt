package com.me.ubox.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 点播播放偏好 (设置页 → 播放).
 *
 *   autoSwitchLine → 播放失败时自动换到下一条线路 (默认开启).
 *                    对照 VodViewModel.tryAutoSwitchFlag, 关闭后失败只报错、不自动换线.
 */
object VodPrefs {

    private const val KEY_AUTO_SWITCH_LINE = "vod_auto_switch_line"

    /** 播放失败自动换线路, 默认 true. */
    private val _autoSwitchLine by lazy {
        MutableStateFlow(Ctx.prefs.getBoolean(KEY_AUTO_SWITCH_LINE, true))
    }
    val autoSwitchLine: StateFlow<Boolean> get() = _autoSwitchLine.asStateFlow()

    /** 同步读取当前值 (播放链路在协程里直接判断, 不走 collect). */
    val autoSwitchLineNow: Boolean get() = _autoSwitchLine.value

    fun setAutoSwitchLine(v: Boolean) {
        _autoSwitchLine.value = v
        Ctx.prefs.edit().putBoolean(KEY_AUTO_SWITCH_LINE, v).apply()
    }
}
