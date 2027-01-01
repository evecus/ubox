package com.me.ubox.data

import com.mobile.js.Loge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 引擎日志偏好 (设置页 → 引擎 → 引擎日志).
 *
 * 默认关闭: 不写 engine.log, 也不输出 Loge 的 logcat. 打开后立即生效, 无需重启.
 */
object LogPrefs {

    private const val KEY_ENGINE_LOG_ENABLED = "engine_log_enabled"

    private val _engineLogEnabled = MutableStateFlow(false)
    val engineLogEnabled: StateFlow<Boolean> = _engineLogEnabled.asStateFlow()

    fun load() {
        apply(Ctx.prefs.getBoolean(KEY_ENGINE_LOG_ENABLED, false))
    }

    fun setEngineLogEnabled(v: Boolean) {
        apply(v)
        Ctx.prefs.edit().putBoolean(KEY_ENGINE_LOG_ENABLED, v).apply()
    }

    private fun apply(v: Boolean) {
        _engineLogEnabled.value = v
        Loge.enabled = v
    }
}
