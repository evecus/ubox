package com.me.ubox.player

import android.view.Surface
import com.me.ubox.data.Ctx
import com.me.ubox.ui.AppSnackbar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 一次播放请求 (点播/直播共用): 地址 + 请求头 + 显式类型 + 起始位置 + 是否直播.
 *
 * [live] 只作内核调参用 (直播走低延迟: 关闭/减小缓冲、减小探测时长),
 * 不参与地址解析.
 */
data class PlayRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
    val startMs: Long = 0L,
    val live: Boolean = false,
)

/** 播放内核事件回调 (点播页/直播页共用). */
interface PlayerListener {

    /** 已就绪: 可 seek, 时长可用 (直播可能为 0). 每个媒体项只回调一次. */
    fun onReady() {}

    fun onPlayingChanged(playing: Boolean) {}

    fun onBuffering(buffering: Boolean) {}

    fun onEnded() {}

    /** 播放失败. [message] 已带内核与解码方式信息, 直接展示即可. */
    fun onError(code: Int, message: String) {}

    /**
     * 视频尺寸变化 (宽高 + 像素宽高比; 方形像素为 1f).
     * [rotationDegrees] 为元数据旋转角: 90/270 时表示解码输出帧已转正 (宽高互换),
     * 上层应以互换后的显示宽高计算画面比例. 软解/不支持旋转元数据的内核恒为 0.
     */
    fun onVideoSize(width: Int, height: Int, pixelRatio: Float = 1f, rotationDegrees: Int = 0) {}

    /** 提示类信息 (如"硬解失败, 已切换软解"), 用 Snackbar 展示. */
    fun onNotice(message: String) {}
}

/**
 * 播放内核抽象: 上层 (点播/直播 ViewModel) 只依赖本接口.
 *
 * 生命周期: [open] → [play] → … → [stop] (换源) / [release] (退出页面).
 * 表面可随时 [setSurface] 挂载/摘除 (全屏切换、页面重建后重新挂载).
 */
interface PlayerEngine {

    val isPlaying: Boolean

    /** 当前位置 (ms, 未就绪时为 0). */
    val currentPosition: Long

    /** 总时长 (ms); 直播/未知时为 0. */
    val duration: Long

    /** 已缓冲位置 (ms). */
    val bufferedPosition: Long

    var listener: PlayerListener?

    /** 挂载/摘除渲染表面. */
    fun setSurface(surface: Surface?)

    /** 是否处于"要播放"状态 (缓冲中也为 true; 用户暂停 / 退到后台为 false). */
    val wantsPlay: Boolean

    /** 应用进出后台. 退到后台立即暂停, 且期间 [play] 无效. */
    fun setForeground(foreground: Boolean)

    /** 准备播放 (不自动播: 由调用方决定 [play]). */
    fun open(request: PlayRequest)

    fun play()

    fun pause()

    /** 停止当前媒体项 (换源/切 Tab); 表面与监听器保留. */
    fun stop()

    fun seekTo(ms: Long)

    /** 倍速 (1f = 正常). */
    fun setSpeed(speed: Float)

    /** 释放内核 (页面销毁). */
    fun release()

    /** 当前内核 + 解码方式描述 (错误提示用). */
    fun describe(): String
}

object PlayerEngines {

    /** 没有可用视频解码器时的错误码 (与内核无关的统一码). */
    const val ERROR_NO_DECODER = -1000

    /**
     * 创建内核. 按 [PlayerPrefs] 选择 ExoPlayer / mpv;
     * mpv 组件 ([MpvDecoder]) 未就绪时回退 ExoPlayer 并提示 (组件需在设置页手动下载).
     */
    fun create(live: Boolean = false): PlayerEngine {
        if (PlayerPrefs.current == PlayerPrefs.MPV && MpvDecoder.ready) return MpvEngine(live)
        if (PlayerPrefs.current == PlayerPrefs.MPV) AppSnackbar.show("mpv 组件未就绪, 使用 ExoPlayer 播放")
        return ExoEngine(live)
    }
}

/**
 * 播放内核选择 (设置页 → 播放 → 播放内核), 点播/直播/投屏共用.
 *
 *   exo  ExoPlayer (media3): 默认. 解码方式见 [DecoderPrefs], FFmpeg 软解兜底.
 *   mpv  libmpv (mpv-android 构建): 全能内核, 格式兼容性最好;
 *        需先在设置页手动下载"mpv 组件". 进程内单会话 (libplayer.so 全局单句柄),
 *        点播/直播共享一个实例, 切页后需重新触发播放.
 *
 * 切换后对已创建的引擎不生效 (引擎在进入页面时创建一次), 重新进入点播/直播页生效.
 */
object PlayerPrefs {

    const val EXO = "exo"
    const val MPV = "mpv"

    private const val KEY = "player_kernel"

    /** 设置页选项顺序 (ExoPlayer / mpv). */
    private val ORDER = listOf(EXO, MPV)

    private val _mode by lazy { MutableStateFlow(normalize(Ctx.prefs.getString(KEY, EXO))) }

    /** 当前内核 (设置页观察). */
    val mode: StateFlow<String> get() = _mode.asStateFlow()

    val current: String get() = _mode.value

    /** 全部可选项 (设置页单选列表). */
    fun options(): List<String> = ORDER

    fun label(value: String): String = if (value == MPV) "mpv" else "ExoPlayer"

    /** 一句话说明 (设置页列表副标题). */
    fun description(value: String): String = if (value == MPV) {
        "libmpv 全能内核, 需先下载组件"
    } else {
        "media3 内核, FFmpeg 软解兜底"
    }

    private fun normalize(value: String?): String = if (value in ORDER) value!! else EXO

    fun setMode(value: String) {
        val v = normalize(value)
        _mode.value = v
        Ctx.prefs.edit().putString(KEY, v).apply()
    }
}
