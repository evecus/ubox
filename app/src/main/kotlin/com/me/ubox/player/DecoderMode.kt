package com.me.ubox.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.me.ubox.data.Ctx
import com.me.ubox.ui.AppSnackbar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 解码方式设置 (设置页 → 播放 → 点播解码 / 直播解码). 两项各自保存, 选项与逻辑相同.
 *
 * 四档 (已移除 EXO 软解):
 *   auto   自动 (默认): 按 EXO硬解 → IJK硬解 → IJK软解 依次尝试 (见 [DecoderEngine]);
 *   exo_hw EXO硬解: 只用硬件 MediaCodec;
 *   ijk_hw IJK硬解: ijkplayer + MediaCodec ([IjkEngine], 需在设置页手动下载 [IjkCore]);
 *   ijk_sw IJK软解: ijkplayer + 内置 FFmpeg ([IjkEngine], 需在设置页手动下载 [IjkCore]).
 *
 * 手动指定某一档时不自动切换解码方式.
 * IJK 两档只在 [IjkCore] 就绪后出现在设置列表里 ([options] 过滤).
 * 音频始终自动兜底: Exo 路径由内置 libffmpegJNI.so 的 FfmpegAudioRenderer 接管
 * (AC3/EAC3/DTS/TrueHD/MLP/FLAC/ALAC 等), IJK 路径由内置 FFmpeg 解码.
 */
object DecoderPrefs {

    const val AUTO = "auto"
    const val EXO_HW = "exo_hw"
    const val IJK_HW = "ijk_hw"
    const val IJK_SW = "ijk_sw"

    /** 点播沿用旧键, 用户之前选过的解码方式保留. */
    private const val KEY_VOD = "decoder_mode"
    private const val KEY_LIVE = "decoder_mode_live"

    /** 设置页选项顺序. */
    private val ORDER = listOf(AUTO, EXO_HW, IJK_HW, IJK_SW)

    /** 自动模式的尝试顺序. */
    private val AUTO_CHAIN = listOf(EXO_HW, IJK_HW, IJK_SW)

    /** 旧版三档 (自动/硬解/软解) 及已移除的 exo_sw 迁移; "auto" 与现在的自动同名. */
    private val LEGACY = mapOf(
        "hard" to EXO_HW,
        "soft" to AUTO,
        "exo_sw" to AUTO,
    )

    private val _vodMode by lazy { MutableStateFlow(normalize(Ctx.prefs.getString(KEY_VOD, null))) }
    private val _liveMode by lazy { MutableStateFlow(normalize(Ctx.prefs.getString(KEY_LIVE, null))) }

    /** 当前解码方式 (设置页观察). */
    val vodMode: StateFlow<String> get() = _vodMode.asStateFlow()
    val liveMode: StateFlow<String> get() = _liveMode.asStateFlow()

    fun current(live: Boolean): String = if (live) _liveMode.value else _vodMode.value

    /** 全部可选项 (设置页单选列表): IJK 两档只在 IJK 组件就绪后展示. */
    fun options(): List<String> = ORDER.filter { !isIjk(it) || IjkCore.ready }

    fun isIjk(value: String): Boolean = value == IJK_HW || value == IJK_SW

    /** 按设置依次尝试的解码方式; 手动指定时只有一项. 自动模式下组件未就绪的 IJK 档跳过. */
    fun chain(value: String): List<String> =
        if (value == AUTO) AUTO_CHAIN.filter { !isIjk(it) || IjkCore.ready } else listOf(value)

    private fun normalize(value: String?): String = when (value) {
        in ORDER -> value!!
        in LEGACY -> LEGACY[value]!!
        else -> AUTO
    }

    fun setMode(live: Boolean, value: String) {
        val v = normalize(value)
        (if (live) _liveMode else _vodMode).value = v
        Ctx.prefs.edit().putString(if (live) KEY_LIVE else KEY_VOD, v).apply()
    }

    /** 清除 IJK 组件后: 点播/直播都回退到 EXO 硬解并持久化. */
    fun fallbackToExoHw() {
        setMode(live = false, EXO_HW)
        setMode(live = true, EXO_HW)
    }

    fun label(value: String): String = when (value) {
        EXO_HW -> "EXO硬解"
        IJK_HW -> "IJK硬解"
        IJK_SW -> "IJK软解"
        else -> "自动"
    }

    /** 一句话说明 (设置页列表副标题, 保持单行可读). */
    fun description(value: String): String = when (value) {
        EXO_HW -> "EXO 硬解 (音频自动软解)"
        IJK_HW -> "IJK 硬解 (MediaCodec)"
        IJK_SW -> "IJK 全软解 (FFmpeg)"
        else -> "失败时自动切换解码方式"
    }
}

/**
 * 每个 ExoPlayer 一个, 点播/直播共用.
 *
 * 视频只用硬件 MediaCodec (失败时由 [DecoderEngine] 自动链切到 IJK);
 * 音频在 MediaCodec 之后追加 [FfmpegAudioRenderer] (来自 libffmpegJNI.so):
 * 硬解优先, 设备不支持 AC3/EAC3/DTS/TrueHD 等编码时自动回落 FFmpeg 软解.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class DecoderController {

    private var audioNoticeShown = false

    /** 创建按解码方式配置好的 ExoPlayer. 必须在主线程调用. */
    fun createPlayer(live: Boolean): ExoPlayer {
        val renderers = object : DefaultRenderersFactory(Ctx.app) {
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                super.buildAudioRenderers(
                    context, extensionRendererMode, mediaCodecSelector,
                    enableDecoderFallback, audioSink, eventHandler, eventListener, out,
                )
                // 放在 MediaCodec 音频渲染器之后: 硬解优先, 不支持的编码自动回落音频软解.
                out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
            }
        }
            // OFF: 不加载 AAR 里的空壳 ExperimentalFfmpegVideoRenderer, 只注册音频软解.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setMediaCodecSelector(hardwareSelector)
            // 同类解码器列表内初始化失败时依次尝试下一个 (例如多个硬件解码器)
            .setEnableDecoderFallback(true)
        return ExoPlayer.Builder(Ctx.app, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(PlayerDataSourceFactory))
            .setLoadControl(BufferProfile.loadControl(Ctx.app, live))
            // 音频焦点: 其他应用开始出声时自动暂停/压低; 拔耳机时暂停.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    /** 只用硬件 MediaCodec; 音频不支持时回落 FfmpegAudioRenderer, 视频失败时切 IJK. */
    private val hardwareSelector = MediaCodecSelector { mimeType, secure, tunneling ->
        MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
            .filter { it.hardwareAccelerated }
    }

    /** 即将播放新的媒体项 (换集 / 换台 / 换源 / 重试). */
    fun newItem() {
        audioNoticeShown = false
    }

    /** 给错误提示用: 当前实际使用的解码方式. */
    fun describe(): String = "硬解"

    /** [onTracks] 的结果. */
    enum class TracksCheck { OK, UNSUPPORTED }

    /**
     * 轨道变化时调用. 启用的渲染器里没有任何一个支持该视频轨 (轨道被静默丢弃, 只播声音):
     * 直接按失败处理让调用方报错.
     */
    fun onTracks(player: ExoPlayer, tracks: Tracks): TracksCheck {
        if (!audioNoticeShown && tracks.containsType(C.TRACK_TYPE_AUDIO) &&
            !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)
        ) {
            audioNoticeShown = true
            AppSnackbar.show("该音频格式不受支持 (libffmpegJNI.so 不可用)")
        }
        val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        if (!hasVideo || tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) return TracksCheck.OK
        return TracksCheck.UNSUPPORTED
    }

    fun unsupportedMessage(): String = "播放失败: 当前设备不支持该视频的解码"
}
