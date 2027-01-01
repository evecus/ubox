package com.me.ubox.player

import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * ExoPlayer (media3) 内核.
 *
 * 解码器过滤 (EXO硬解/EXO软解) 由 [DecoderController] 负责 (见 DecoderMode.kt),
 * 本类只做 内核事件 → [PlayerListener] 的翻译, 让上层与内核无关.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class ExoEngine(private val live: Boolean = false) : PlayerEngine {

    private val decoder = DecoderController()
    private var exo: ExoPlayer = decoder.createPlayer(live)

    private var surface: Surface? = null

    override var listener: PlayerListener? = null

    /** 应用在后台时拒绝一切起播 (解析晚到、自动重试等都走 play). */
    private var background = false

    /** 连续"落后直播窗口"次数, 就绪后清零. */
    private var behindWindowCount = 0

    /** 当前媒体项是否已回调过 onReady (自动回退重新 prepare 时复位). */
    private var ready = false

    private val playerListener = object : Player.Listener {

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            listener?.onPlayingChanged(isPlaying)
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> listener?.onBuffering(true)
                Player.STATE_READY -> {
                    listener?.onBuffering(false)
                    behindWindowCount = 0
                    if (!ready) {
                        ready = true
                        listener?.onReady()
                    }
                }
                Player.STATE_ENDED -> listener?.onEnded()
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // 直播卡顿后落到了播放列表窗口之外: 跳回最新位置即可, 不必换线路.
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW &&
                behindWindowCount < 3
            ) {
                behindWindowCount++
                exo.seekToDefaultPosition()
                exo.prepare()
                return
            }
            listener?.onBuffering(false)
            // 只给用户看简短中文, 技术细节 (错误码 / 异常类名) 只进日志.
            android.util.Log.w("ExoEngine", "play error ${error.errorCodeName}", error)
            listener?.onError(error.errorCode, "播放失败: ${com.me.ubox.ui.ErrorText.playback(error)}")
        }

        override fun onTracksChanged(tracks: Tracks) {
            // 硬解/软解模式没有可用视频解码器: ExoPlayer 只会静音只放声音, 这里按失败处理.
            if (decoder.onTracks(exo, tracks) == DecoderController.TracksCheck.UNSUPPORTED) {
                exo.stop()
                listener?.onBuffering(false)
                listener?.onError(PlayerEngines.ERROR_NO_DECODER, decoder.unsupportedMessage())
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                // pixelWidthHeightRatio 理论上恒为正, 兜底防 0 值把上层比例打成 0 (画面拉伸).
                val ratio = videoSize.pixelWidthHeightRatio
                // Media3 对 SurfaceView 输出由解码器转正画面, 上报的仍是编码前宽高;
                // 旋转角从 videoFormat 取, 90/270 时上层互换宽高后比例才正确.
                val rotation = try { exo.videoFormat?.rotationDegrees ?: 0 } catch (_: Exception) { 0 }
                listener?.onVideoSize(
                    videoSize.width,
                    videoSize.height,
                    if (ratio > 0f) ratio else 1f,
                    if (rotation == 90 || rotation == 270) rotation else 0,
                )
            }
        }
    }

    init {
        exo.addListener(playerListener)
    }

    /** 软解组件就绪后换一个带 FFmpeg 渲染器的播放器, 保留表面/倍速/播放意图. */
    private fun rebuild() {
        val old = exo
        val playWhenReady = old.playWhenReady
        val speed = old.playbackParameters.speed
        old.removeListener(playerListener)
        old.release()
        exo = decoder.createPlayer(live)
        exo.addListener(playerListener)
        exo.setVideoSurface(surface)
        exo.setPlaybackSpeed(speed)
        exo.playWhenReady = playWhenReady
    }

    override val isPlaying: Boolean get() = exo.isPlaying

    override val currentPosition: Long get() = exo.currentPosition.coerceAtLeast(0L)

    override val duration: Long
        get() = if (exo.duration == C.TIME_UNSET) 0L else exo.duration.coerceAtLeast(0L)

    override val bufferedPosition: Long get() = exo.bufferedPosition.coerceAtLeast(0L)

    override fun setSurface(surface: Surface?) {
        this.surface = surface
        exo.setVideoSurface(surface)
    }

    override fun open(request: PlayRequest) {
        PlayerHeaders.current = request.headers
        ready = false
        behindWindowCount = 0
        if (decoder.needsRebuild()) rebuild()
        decoder.newItem()
        val item = MediaItem.Builder()
            .setUri(request.url)
            .apply { request.mimeType?.let { setMimeType(it) } }
            .build()
        if (request.startMs > 0) exo.setMediaItem(item, request.startMs) else exo.setMediaItem(item)
        exo.prepare()
    }

    override val wantsPlay: Boolean get() = exo.playWhenReady

    override fun setForeground(foreground: Boolean) {
        background = !foreground
        if (background) exo.pause()
    }

    override fun play() {
        if (!background) exo.play()
    }

    override fun pause() {
        exo.pause()
    }

    override fun stop() {
        exo.stop()
        ready = false
    }

    override fun seekTo(ms: Long) {
        exo.seekTo(ms)
    }

    override fun setSpeed(speed: Float) {
        exo.setPlaybackSpeed(speed)
    }

    override fun release() {
        exo.release()
    }

    override fun describe(): String = "${DecoderPrefs.kernelName()} · ${decoder.describe()}"
}
