package com.me.ubox.data

import com.me.ubox.data.Ctx.prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 主题模式 (跟随系统 / 浅色 / 深色) 的持久化与全局通知.
 *
 * 对照 [HomePrefs] 的写法: SharedPreferences 落盘 + StateFlow 通知,
 * 设置页切换后 [com.me.ubox.ui.theme.UBoxTheme] 立即重组整棵 UI 树 (三端统一).
 */
object ThemePrefs {

    const val MODE_FOLLOW_SYSTEM = 0
    const val MODE_LIGHT = 1
    const val MODE_DARK = 2

    private const val KEY_THEME_MODE = "theme_mode"

    private val _mode = MutableStateFlow(MODE_FOLLOW_SYSTEM)
    val mode: StateFlow<Int> = _mode.asStateFlow()

    fun load() {
        _mode.value = prefs.getInt(KEY_THEME_MODE, MODE_FOLLOW_SYSTEM).coerceIn(
            MODE_FOLLOW_SYSTEM,
            MODE_DARK,
        )
    }

    fun setMode(mode: Int) {
        val m = mode.coerceIn(MODE_FOLLOW_SYSTEM, MODE_DARK)
        // 切换主题模式 => 恢复该主题原本的背景.
        if (m != _mode.value) Wallpaper.clear()
        _mode.value = m
        prefs.edit().putInt(KEY_THEME_MODE, m).apply()
    }

    /** 设置页选项文案. */
    fun label(mode: Int): String = when (mode) {
        MODE_LIGHT -> "浅色"
        MODE_DARK -> "深色"
        else -> "跟随系统"
    }
}
