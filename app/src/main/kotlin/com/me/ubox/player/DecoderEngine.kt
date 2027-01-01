package com.me.ubox.player

import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.me.ubox.ui.AppSnackbar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tv.danmaku.ijk.media.player.AbstractMediaPlayer

/** 换解码方式后等新 Surface 的最长时间. */
private const val SURFACE_WAIT_MS = 1_500L

/**
 * 按解码设置选择内核, 自动模式下播放失败时换下一种解码方式续播 (见 [DecoderPrefs.chain]).
 * 对上层仍是一个普通的 [PlayerEngine]: 全部方式都失败后才回调 [PlayerListener.onError].
 *
 * - 设置改动后, 下次 [open] 生效;
 * - 同一地址的重连沿用上次切换到的解码方式, 换了地址从头尝试;
 * - 网络类错误换解码方式没有意义, 直接交给上层重试 / 换线路.
 */
class DecoderEngine(private val live: Boolean) : PlayerEngine {

    private val handler = Handler(Looper.getMainLooper())

    private var delegate: PlayerEngine? = null

    /** [delegate] 对应的解码方式. */
    private var delegateMode = ""

    private var chain: List<String> = emptyList()
    private var step = 0

    /** 当前尝试序列属于哪个 (地址, 设置). */
    private var chainKey: Pair<String, String>? = null

    private var request: PlayRequest? = null
    private var surface: Surface? = null

    /** 软解画过的 Surface: MediaCodec 无法再接到它上面. */
    private var cpuSurface: Surface? = null

    private val _surfaceGeneration = MutableStateFlow(0)

    /** 变化时界面需要重建 SurfaceView. */
    val surfaceGeneration: StateFlow<Int> = _surfaceGeneration.asStateFlow()

    private var speed = 1f
    private var foreground = true

    /** [delegate] 不可用 (尚未创建 / 切换中) 期间的播放意图. */
    private var playIntent = false

    /** 等待执行的切换; 非空表示 [delegate] 还没打开当前请求. */
    private var pending: Runnable? = null

    /** 非空表示在等新 Surface, 值为到手后要打开的解码方式. */
    private var waitingMode: String? = null

    /** 最近的播放进度, 切换时按它续播. */
    private var lastPosition = 0L

    /** 切换后新内核就绪前对外报告的进度 (-1 = 不在切换). */
    private var resumeMs = -1L

    /** 切换期间用户拖过进度条, 就绪后补一次 seek. */
    private var seekOnReady = false

    override var listener: PlayerListener? = null

    override val isPlaying: Boolean get() = pending == null && delegate?.isPlaying == true

    override val currentPosition: Long
        get() {
            if (resumeMs >= 0) return resumeMs
            val position = delegate?.currentPosition ?: 0L
            if (position > 0) lastPosition = position
            return position
        }

    override val duration: Long get() = delegate?.duration ?: 0L

    override val bufferedPosition: Long get() = delegate?.bufferedPosition ?: 0L

    override val wantsPlay: Boolean
        get() = if (pending == null) delegate?.wantsPlay ?: playIntent else playIntent

    override fun open(request: PlayRequest) {
        playIntent = wantsPlay
        cancelPending()
        val mode = DecoderPrefs.current(request.live)
        val key = request.url to mode
        if (key != chainKey) {
            chainKey = key
            chain = DecoderPrefs.chain(mode)
            step = 0
        }
        this.request = request
        resumeMs = -1L
        seekOnReady = false
        lastPosition = request.startMs
        start()
    }

    /** 用 [chain] 当前这一档打开 [request]. */
    private fun start() {
        var mode = chain.getOrNull(step) ?: return
        if (DecoderPrefs.isIjk(mode) && !IjkCore.ready) {
            AppSnackbar.show("IJK 组件未就绪, 暂用 ExoPlayer 播放")
            mode = DecoderPrefs.EXO_HW
        }
        val current = surface
        if (usesMediaCodec(mode) && current != null && current === cpuSurface) {
            // 先换一个新 Surface, 到了 (或等超时) 再打开.
            releaseDelegate()
            waitingMode = mode
            val task = Runnable { resumeAfterSurface(mode) }
            pending = task
            handler.postDelayed(task, SURFACE_WAIT_MS)
            _surfaceGeneration.value++
            return
        }
        launch(mode)
    }

    private fun resumeAfterSurface(mode: String) {
        cancelPending()
        launch(mode)
    }

    private fun launch(mode: String) {
        val request = request ?: return
        var engine = delegate
        if (engine == null || delegateMode != mode) {
            releaseDelegate()
            engine = when (mode) {
                DecoderPrefs.IJK_HW -> IjkEngine(live, hw = true)
                DecoderPrefs.IJK_SW -> IjkEngine(live, hw = false)
                else -> ExoEngine(live, mode)
            }
            delegate = engine
            delegateMode = mode
            engine.listener = forwarder(engine)
            engine.setSurface(surface)
            engine.setSpeed(speed)
            if (!foreground) engine.setForeground(false)
        }
        markSurface()
        engine.open(if (resumeMs >= 0) request.copy(startMs = resumeMs) else request)
        if (playIntent) engine.play() else engine.pause()
    }

    private fun forwarder(source: PlayerEngine) = object : PlayerListener {

        private val active: Boolean get() = source === delegate && pending == null

        override fun onReady() {
            if (!active) return
            if (seekOnReady) source.seekTo(resumeMs)
            seekOnReady = false
            resumeMs = -1L
            listener?.onReady()
        }

        override fun onPlayingChanged(playing: Boolean) {
            if (source === delegate) listener?.onPlayingChanged(playing)
        }

        override fun onBuffering(buffering: Boolean) {
            if (active) listener?.onBuffering(buffering)
        }

        override fun onEnded() {
            if (active) listener?.onEnded()
        }

        override fun onError(code: Int, message: String) {
            if (!active) return
            if (step < chain.lastIndex && shouldFallback(delegateMode, code)) {
                fallback(source)
            } else {
                listener?.onError(code, message)
            }
        }

        override fun onVideoSize(width: Int, height: Int, pixelRatio: Float, rotationDegrees: Int) {
            if (active) listener?.onVideoSize(width, height, pixelRatio, rotationDegrees)
        }

        override fun onNotice(message: String) {
            if (active) listener?.onNotice(message)
        }
    }

    private fun fallback(failed: PlayerEngine) {
        playIntent = failed.wantsPlay
        val position = failed.currentPosition.takeIf { it > 0 } ?: lastPosition
        lastPosition = position
        resumeMs = if (request?.live == true) -1L else position
        step++
        val notice = "${DecoderPrefs.label(delegateMode)}播放失败, 切换到 ${DecoderPrefs.label(chain[step])}"
        // 不能在内核自己的回调里释放它.
        val task = Runnable {
            cancelPending()
            releaseDelegate()
            listener?.onNotice(notice)
            // 失败的内核已报过缓冲结束: 重新进入缓冲, 上层的超时换线路才继续有效.
            listener?.onBuffering(true)
            start()
        }
        pending = task
        handler.post(task)
    }

    private fun shouldFallback(mode: String, code: Int): Boolean =
        if (DecoderPrefs.isIjk(mode)) {
            code != AbstractMediaPlayer.MEDIA_ERROR_IO
        } else {
            // 1002 = 落后于直播窗口; 2xxx = 网络/读取; 6xxx = DRM (其他内核也放不了).
            code != 1002 && code !in 2000..2999 && code !in 6000..6999
        }

    private fun usesMediaCodec(mode: String): Boolean = when (mode) {
        DecoderPrefs.IJK_SW -> false
        DecoderPrefs.EXO_SW -> !SoftDecoder.ready
        else -> true
    }

    private fun markSurface() {
        if (delegate != null && !usesMediaCodec(delegateMode)) surface?.let { cpuSurface = it }
    }

    private fun cancelPending() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        waitingMode = null
    }

    private fun releaseDelegate() {
        val old = delegate ?: return
        delegate = null
        delegateMode = ""
        old.listener = null
        old.release()
    }

    override fun setSurface(surface: Surface?) {
        this.surface = surface
        delegate?.setSurface(surface)
        markSurface()
        val mode = waitingMode
        if (mode != null && surface != null && surface !== cpuSurface) resumeAfterSurface(mode)
    }

    override fun setForeground(foreground: Boolean) {
        this.foreground = foreground
        if (!foreground) playIntent = false
        delegate?.setForeground(foreground)
    }

    override fun play() {
        if (!foreground) return
        playIntent = true
        if (pending == null) delegate?.play()
    }

    override fun pause() {
        playIntent = false
        delegate?.pause()
    }

    override fun stop() {
        playIntent = wantsPlay
        cancelPending()
        resumeMs = -1L
        seekOnReady = false
        delegate?.stop()
    }

    override fun seekTo(ms: Long) {
        lastPosition = ms
        if (resumeMs >= 0) {
            resumeMs = ms
            seekOnReady = true
        }
        delegate?.seekTo(ms)
    }

    override fun setSpeed(speed: Float) {
        this.speed = speed
        delegate?.setSpeed(speed)
    }

    override fun release() {
        cancelPending()
        releaseDelegate()
    }

    override fun describe(): String = delegate?.describe() ?: DecoderPrefs.label(DecoderPrefs.current(live))
}
