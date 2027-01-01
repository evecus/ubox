package com.me.ubox.ui.cast

import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.me.ubox.cast.CastCommand
import com.me.ubox.cast.CastReceiver
import com.me.ubox.cast.CastRequest
import com.me.ubox.cast.PlaybackStatus
import com.me.ubox.danmaku.DanmakuLoadResult
import com.me.ubox.danmaku.DanmakuManager
import com.me.ubox.danmaku.DanmuSearchResult
import com.me.ubox.danmaku.DanmuSettings
import com.me.ubox.player.PlayRequest
import com.me.ubox.player.PlayerEngines
import com.me.ubox.player.PlayerListener
import com.me.ubox.player.inferMimeType
import com.me.ubox.ui.AppSnackbar
import com.me.ubox.ui.player.PlayerOptions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CastPlayState(
    val title: String = "",
    val live: Boolean = false,
    val playing: Boolean = false,
    val buffering: Boolean = true,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val aspect: Float = 0f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val error: String = "",
    /** 倍速 / 画面比例 / 长按加速, 与点播全屏一致. */
    val speed: Float = 1.0f,
    val scaleType: Int = 0,
    val boosting: Boolean = false,
)

/** 投屏播放器: 跟随 [CastReceiver] 的内容与命令, 并回报状态. */
class CastPlayViewModel : ViewModel() {

    private val engine = PlayerEngines.create()
    val surfaceGeneration = engine.surfaceGeneration
    private var inBackground = false
    private var playOnForeground = false
    private val _state = MutableStateFlow(CastPlayState())
    val state: StateFlow<CastPlayState> = _state.asStateFlow()

    private var request: CastRequest? = null
    private var ended = false
    private var danmakuJob: Job? = null

    init {
        engine.listener = object : PlayerListener {
            override fun onPlayingChanged(playing: Boolean) {
                _state.update { it.copy(playing = playing) }
            }

            override fun onBuffering(buffering: Boolean) {
                _state.update { it.copy(buffering = buffering) }
            }

            override fun onEnded() {
                ended = true
                CastReceiver.endPlayback()
            }

            override fun onNotice(message: String) {
                AppSnackbar.show(message)
            }

            override fun onError(code: Int, message: String) {
                _state.update { it.copy(error = message, buffering = false) }
            }

            override fun onVideoSize(width: Int, height: Int, pixelRatio: Float, rotationDegrees: Int) {
                if (width <= 0 || height <= 0) return
                val ratio = if (pixelRatio > 0f) pixelRatio else 1f
                val rotated = rotationDegrees == 90 || rotationDegrees == 270
                val w = if (rotated) height else width
                val h = if (rotated) width else height
                _state.update { it.copy(aspect = w * ratio / h, videoWidth = w, videoHeight = h) }
            }
        }
        viewModelScope.launch {
            CastReceiver.current.filterNotNull().collect { open(it) }
        }
        viewModelScope.launch {
            CastReceiver.commands.collect {
                when (it) {
                    CastCommand.Play -> play()
                    CastCommand.Pause -> pause()
                    is CastCommand.Seek -> seekTo(it.positionMs)
                }
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(300)
                val position = engine.currentPosition
                val duration = engine.duration
                _state.update { it.copy(positionMs = position, durationMs = duration, bufferedMs = engine.bufferedPosition) }
                val current = request ?: continue
                val s = _state.value
                val transport = when {
                    s.error.isNotEmpty() || ended -> "STOPPED"
                    s.playing -> "PLAYING"
                    s.buffering -> "TRANSITIONING"
                    else -> "PAUSED_PLAYBACK"
                }
                CastReceiver.report(current.seq, PlaybackStatus(transport, position, duration))
            }
        }
    }

    private fun open(next: CastRequest) {
        if (next.seq == request?.seq) return
        request = next
        ended = false
        val media = next.media
        val s = _state.value
        _state.value = s.copy(
            title = media.title,
            live = media.live,
            playing = false,
            buffering = true,
            positionMs = 0L,
            durationMs = 0L,
            bufferedMs = 0L,
            videoWidth = 0,
            videoHeight = 0,
            error = "",
        )
        try {
            engine.setSpeed(if (s.boosting) PlayerOptions.BOOST_SPEED else s.speed)
            engine.open(
                PlayRequest(
                    url = media.url,
                    headers = media.headers,
                    mimeType = media.mimeType ?: inferMimeType(media.url),
                    startMs = if (media.live) 0L else media.startMs,
                    live = media.live,
                )
            )
            engine.play()
            playOnForeground = inBackground
            startDanmaku(media.title)
        } catch (e: Exception) {
            _state.update { it.copy(error = "播放失败", buffering = false) }
        }
    }

    fun play() = engine.play()

    fun pause() = engine.pause()

    fun playOrPause() {
        if (engine.isPlaying) engine.pause() else engine.play()
    }

    fun seekTo(ms: Long) {
        if (_state.value.live) return
        val duration = engine.duration
        engine.seekTo(if (duration > 0) ms.coerceIn(0L, duration) else ms.coerceAtLeast(0L))
    }

    fun seekBy(seconds: Int) = seekTo(engine.currentPosition + seconds * 1000L)

    fun setSpeed(v: Float) {
        _state.update { it.copy(speed = v) }
        if (!_state.value.boosting) engine.setSpeed(v)
    }

    fun setScale(type: Int) {
        _state.update { it.copy(scaleType = type.coerceIn(0, PlayerOptions.SCALE_NAMES.size - 1)) }
    }

    fun boostStart() {
        if (_state.value.boosting || !engine.isPlaying) return
        _state.update { it.copy(boosting = true) }
        engine.setSpeed(PlayerOptions.BOOST_SPEED)
    }

    fun boostEnd() {
        if (!_state.value.boosting) return
        _state.update { it.copy(boosting = false) }
        engine.setSpeed(_state.value.speed)
    }

    // ================= 弹幕 =================

    private fun startDanmaku(title: String) {
        danmakuJob?.cancel()
        val name = title.trim()
        if (name.isEmpty()) return
        danmakuJob = viewModelScope.launch {
            if (!DanmuSettings.open) return@launch
            val result = DanmakuManager.loadBySearch(name, "")
            if (result == DanmakuLoadResult.OK) {
                AppSnackbar.show("弹幕加载成功 (${DanmakuManager.danmakuCount}条)")
            }
        }
    }

    fun toggleDanmu() {
        viewModelScope.launch {
            val next = !DanmuSettings.open
            DanmuSettings.setOpen(next)
            DanmakuManager.applySettings()
            if (next && !DanmakuManager.hasDanmaku) startDanmaku(_state.value.title)
            AppSnackbar.show(if (next) "弹幕已开启" else "弹幕已关闭")
        }
    }

    fun loadDanmakuResult(result: DanmuSearchResult) {
        danmakuJob?.cancel()
        AppSnackbar.show("弹幕加载中…")
        danmakuJob = viewModelScope.launch {
            val outcome = com.me.ubox.danmaku.DanmakuApi.loadSearchResult(result)
            if (outcome.source.isEmpty()) {
                AppSnackbar.show(outcome.error.ifEmpty { "弹幕加载失败" })
            } else {
                when (DanmakuManager.loadSource(outcome.source)) {
                    DanmakuLoadResult.OK ->
                        AppSnackbar.show("弹幕加载成功 (${DanmakuManager.danmakuCount}条)")
                    DanmakuLoadResult.EMPTY -> AppSnackbar.show("该弹幕内容为空")
                    DanmakuLoadResult.FAILED -> AppSnackbar.show("弹幕加载失败")
                    else -> Unit
                }
            }
        }
    }

    fun attachSurface(surface: Surface) = engine.setSurface(surface)

    fun detachSurface() = engine.setSurface(null)

    /** 不支持后台播放. */
    fun onBackground() {
        inBackground = true
        engine.setForeground(false)
    }

    fun onForeground() {
        inBackground = false
        engine.setForeground(true)
        // 投屏是在后台时到达的: 界面回来后补上起播.
        if (playOnForeground) {
            playOnForeground = false
            engine.play()
        }
    }

    override fun onCleared() {
        danmakuJob?.cancel()
        engine.release()
    }
}
