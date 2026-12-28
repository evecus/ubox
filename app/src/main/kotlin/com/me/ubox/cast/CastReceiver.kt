package com.me.ubox.cast

import android.content.Context
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.me.ubox.data.Ctx
import com.me.ubox.ui.AppSnackbar
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/** 播放页要播的内容; [seq] 区分每一次投屏. */
data class CastRequest(val seq: Long, val media: CastMedia)

sealed interface CastCommand {
    data object Play : CastCommand
    data object Pause : CastCommand
    data class Seek(val positionMs: Long) : CastCommand
}

/**
 * 被投屏端 (仅 TV 模式): 管理 [DlnaRenderer] 的生命周期, 并在网络线程与播放页之间传话.
 * [current] 非空时 UBoxApp 打开投屏播放页.
 */
object CastReceiver : RendererHandler {

    private val io = Executors.newSingleThreadExecutor()
    private var renderer: DlnaRenderer? = null
    private var lock: WifiManager.MulticastLock? = null

    private val _current = MutableStateFlow<CastRequest?>(null)
    val current: StateFlow<CastRequest?> = _current.asStateFlow()

    private val commandChannel = Channel<CastCommand>(Channel.UNLIMITED)
    val commands = commandChannel.receiveAsFlow()

    /** 已 SetAVTransportURI 但还没 Play (或已 Stop, 可再次 Play) 的内容. */
    private var pending: CastMedia? = null
    private var seq = 0L
    private var status = PlaybackStatus()

    fun start() = io.execute {
        if (renderer != null) return@execute
        try {
            val wifi = Ctx.app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            // 不持组播锁, 很多设备收不到 SSDP 搜索包.
            lock = wifi?.createMulticastLock("ubox-cast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            val uuid = Ctx.prefs.getString("cast_uuid", null)
                ?: UUID.randomUUID().toString().also { Ctx.prefs.edit().putString("cast_uuid", it).apply() }
            // 带上 uuid 尾号, 同型号的两台电视也能分开.
            val name = "UBox ${Build.MODEL} (${uuid.takeLast(4)})"
            renderer = DlnaRenderer(uuid, name, this).also { it.start() }
        } catch (e: Exception) {
            Log.w("CastReceiver", "start failed", e)
            release()
            AppSnackbar.show("投屏接收启动失败")
        }
    }

    fun stop() {
        endPlayback()
        synchronized(this) { pending = null }
        io.execute { release() }
    }

    private fun release() {
        runCatching { renderer?.stop() }
        renderer = null
        runCatching { lock?.release() }
        lock = null
    }

    /** 结束当前投屏播放 (遥控器返回 / 控制端 Stop). */
    @Synchronized
    fun endPlayback() {
        val playing = _current.value ?: return
        pending = playing.media.copy(startMs = 0L)
        _current.value = null
        status = PlaybackStatus()
        drainCommands()
    }

    /** 播放页上报状态; 过期页面的上报丢弃. */
    @Synchronized
    fun report(forSeq: Long, value: PlaybackStatus) {
        if (_current.value?.seq == forSeq) status = value
    }

    private fun drainCommands() {
        while (commandChannel.tryReceive().isSuccess) Unit
    }

    // ---------------------------------------------------------------- RendererHandler

    @Synchronized
    override fun onSetMedia(media: CastMedia) {
        pending = media
    }

    @Synchronized
    override fun onPlay() {
        val next = pending
        if (next != null) {
            pending = null
            drainCommands()
            status = PlaybackStatus("TRANSITIONING")
            _current.value = CastRequest(++seq, next)
        } else if (_current.value != null) {
            commandChannel.trySend(CastCommand.Play)
        }
    }

    @Synchronized
    override fun onPause() {
        if (_current.value != null) commandChannel.trySend(CastCommand.Pause)
    }

    override fun onStop() = endPlayback()

    @Synchronized
    override fun onSeek(positionMs: Long) {
        val next = pending
        if (next != null) {
            pending = next.copy(startMs = positionMs)
        } else if (_current.value != null) {
            commandChannel.trySend(CastCommand.Seek(positionMs))
        }
    }

    @Synchronized
    override fun status(): PlaybackStatus = when {
        _current.value != null -> status
        pending != null -> PlaybackStatus("STOPPED")
        else -> PlaybackStatus()
    }

    private val audio get() = Ctx.app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun volume(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max else 0
    }

    override fun setVolume(percent: Int) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * max + 50) / 100, AudioManager.FLAG_SHOW_UI) }
    }
}
