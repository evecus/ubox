package com.me.ubox.ui.cast

import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.me.ubox.cast.CastCommand
import com.me.ubox.cast.CastReceiver
import com.me.ubox.cast.CastRequest
import com.me.ubox.cast.PlaybackStatus
import com.me.ubox.player.PlayRequest
import com.me.ubox.player.PlayerEngine
import com.me.ubox.player.PlayerEngines
import com.me.ubox.player.PlayerListener
import com.me.ubox.player.inferMimeType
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
    val aspect: Float = 0f,
    val error: String = "",
)

/** 投屏播放器: 跟随 [CastReceiver] 的内容与命令, 并回报状态. */
class CastPlayViewModel : ViewModel() {

    private val engine: PlayerEngine = PlayerEngines.create()
    private val _state = MutableStateFlow(CastPlayState())
    val state: StateFlow<CastPlayState> = _state.asStateFlow()

    private var request: CastRequest? = null
    private var ended = false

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

            override fun onError(code: Int, message: String) {
                _state.update { it.copy(error = message, buffering = false) }
            }

            override fun onVideoSize(width: Int, height: Int, pixelRatio: Float, rotationDegrees: Int) {
                if (width <= 0 || height <= 0) return
                val ratio = if (pixelRatio > 0f) pixelRatio else 1f
                val rotated = rotationDegrees == 90 || rotationDegrees == 270
                val w = if (rotated) height else width
                val h = if (rotated) width else height
                _state.update { it.copy(aspect = w * ratio / h) }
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
                _state.update { it.copy(positionMs = position, durationMs = duration) }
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
        _state.value = CastPlayState(title = media.title, live = media.live)
        try {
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

    fun attachSurface(surface: Surface) = engine.setSurface(surface)

    fun detachSurface() = engine.setSurface(null)

    override fun onCleared() {
        engine.release()
    }
}
