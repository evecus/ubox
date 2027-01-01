package com.me.ubox.player

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.me.ubox.data.Ctx
import com.me.ubox.ui.AppSnackbar
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderManager
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderMode as NextDecoderMode
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 解码方式设置 (设置页 → 播放 → 点播解码 / 直播解码). 两项各自保存, 选项与逻辑相同.
 *
 * 五档:
 *   auto   自动 (默认): 按 EXO硬解 → IJK硬解 → IJK软解 → EXO软解 依次尝试 (见 [DecoderEngine]);
 *   exo_hw EXO硬解: 只用硬件 MediaCodec;
 *   ijk_hw IJK硬解: ijkplayer + MediaCodec ([IjkEngine], 需 [IjkCore] 组件);
 *   ijk_sw IJK软解: ijkplayer + 内置 FFmpeg ([IjkEngine], 需 [IjkCore] 组件);
 *   exo_sw EXO软解: FFmpeg/dav1d 软解渲染器 ([SoftDecoder] 组件, 未就绪时按系统软解处理).
 *
 * 手动指定某一档时不自动切换解码方式.
 * IJK 两档只在 [IjkCore] 就绪后出现在设置列表里 ([options] 过滤).
 * 音频始终自动兜底: Exo 路径由 FFmpeg 渲染器接管 (AC3/EAC3/DTS/TrueHD 等),
 * IJK 路径由内置 FFmpeg 解码.
 */
object DecoderPrefs {

    const val AUTO = "auto"
    const val EXO_HW = "exo_hw"
    const val EXO_SW = "exo_sw"
    const val IJK_HW = "ijk_hw"
    const val IJK_SW = "ijk_sw"

    /** 点播沿用旧键, 用户之前选过的解码方式保留. */
    private const val KEY_VOD = "decoder_mode"
    private const val KEY_LIVE = "decoder_mode_live"

    /** 设置页选项顺序. */
    private val ORDER = listOf(AUTO, EXO_HW, IJK_HW, IJK_SW, EXO_SW)

    /** 自动模式的尝试顺序. */
    private val AUTO_CHAIN = listOf(EXO_HW, IJK_HW, IJK_SW, EXO_SW)

    /** 旧版三档 (自动/硬解/软解) 的迁移; "auto" 与现在的自动同名, 无需映射. */
    private val LEGACY = mapOf(
        "hard" to EXO_HW,
        "soft" to EXO_SW,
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

    fun label(value: String): String = when (value) {
        EXO_HW -> "EXO硬解"
        EXO_SW -> "EXO软解 (FFmpeg)"
        IJK_HW -> "IJK硬解"
        IJK_SW -> "IJK软解"
        else -> "自动"
    }

    /** 一句话说明 (设置页列表副标题, 保持单行可读). */
    fun description(value: String): String = when (value) {
        EXO_HW -> "EXO 硬解"
        EXO_SW -> "EXO + FFmpeg 软解"
        IJK_HW -> "IJK 硬解 (MediaCodec)"
        IJK_SW -> "IJK 全软解 (FFmpeg)"
        else -> "失败时自动切换解码方式"
    }
}

/**
 * 每个 ExoPlayer 一个. 按创建时软解组件 ([SoftDecoder]) 是否就绪分两条路径:
 *   就绪   → NextLib 的 [NextRenderersFactory] + [DecoderManager] (MediaCodec + FFmpeg/dav1d);
 *   未就绪 → media3 默认渲染器, 只有 MediaCodec (硬解 / 系统软解).
 *
 * EXO 两档的映射:
 *   exo_hw → HARDWARE  (只用硬 MediaCodec);
 *   exo_sw → FFMPEG    (FFmpeg/dav1d; 组件未就绪时用系统软 MediaCodec 兜底).
 * 音频固定 AUTO, 系统不支持的音频编码 (AC3/EAC3/DTS/TrueHD...) 由 FFmpeg 渲染器接管.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class DecoderController(private val mode: String) {

    /** NextLib 的解码器管理器; null = 本播放器没有 FFmpeg 软解. */
    private var manager: DecoderManager? = null

    private var audioNoticeShown = false

    /** 软解组件在本播放器创建之后才就绪: 需要重建播放器才能用上. */
    fun needsRebuild(): Boolean = manager == null && SoftDecoder.ready

    /** 创建按解码方式配置好的 ExoPlayer (点播/直播共用). 必须在主线程调用. */
    fun createPlayer(live: Boolean): ExoPlayer {
        val decoderManager = if (SoftDecoder.ready) DecoderManager() else null
        manager = decoderManager
        val renderers = if (decoderManager != null) {
            NextRenderersFactory(Ctx.app).setDecoderManager(decoderManager)
        } else {
            DefaultRenderersFactory(Ctx.app).setMediaCodecSelector(systemSelector)
        }
        // 同类解码器列表内初始化失败时依次尝试下一个 (例如多个硬件解码器)
        renderers.setEnableDecoderFallback(true)
        val built = ExoPlayer.Builder(Ctx.app, renderers)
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
        if (decoderManager != null) {
            decoderManager.attach(built)
            decoderManager.selectVideoDecoder(targetMode())
            decoderManager.selectAudioDecoder(NextDecoderMode.AUTO)
        } else if (mode == DecoderPrefs.EXO_SW) {
            AppSnackbar.show("软解组件未就绪, 暂按系统软解解码")
        }
        return built
    }

    /** 默认渲染器用的解码器筛选: 只约束视频. */
    private val systemSelector = MediaCodecSelector { mimeType, secure, tunneling ->
        val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
        if (!MimeTypes.isVideo(mimeType)) {
            all
        } else {
            when (targetMode()) {
                NextDecoderMode.HARDWARE -> all.filter { it.hardwareAccelerated }
                NextDecoderMode.SOFTWARE -> all.filter { it.softwareOnly }
                else -> all.sortedBy { if (it.hardwareAccelerated) 0 else 1 }
            }
        }
    }

    /** 本播放器对应的视频解码模式. */
    private fun targetMode(): NextDecoderMode = when (mode) {
        // 软解组件未就绪时用系统软 MediaCodec 兜底
        DecoderPrefs.EXO_SW ->
            if (manager != null) NextDecoderMode.FFMPEG else NextDecoderMode.SOFTWARE
        else -> NextDecoderMode.HARDWARE
    }

    /** 即将播放新的媒体项 (换集 / 换台 / 换源 / 重试). */
    fun newItem() {
        audioNoticeShown = false
    }

    /** 给错误提示用: 当前实际使用的解码方式. */
    fun describe(): String = when (targetMode()) {
        NextDecoderMode.HARDWARE -> "硬解"
        NextDecoderMode.SOFTWARE -> "系统软解"
        else -> "FFmpeg 软解"
    }

    /** [onTracks] 的结果. */
    enum class TracksCheck { OK, UNSUPPORTED }

    /**
     * 轨道变化时调用. 启用的渲染器里没有任何一个支持该视频轨 (轨道被静默丢弃, 只播声音):
     * 直接按失败处理让调用方报错.
     */
    fun onTracks(player: ExoPlayer, tracks: Tracks): TracksCheck {
        if (manager == null && !audioNoticeShown && tracks.containsType(C.TRACK_TYPE_AUDIO) &&
            !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)
        ) {
            audioNoticeShown = true
            AppSnackbar.show("该音频格式需要软解组件, 当前尚未就绪")
        }
        val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        if (!hasVideo || tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) return TracksCheck.OK
        return TracksCheck.UNSUPPORTED
    }

    fun unsupportedMessage(): String = "播放失败: 当前设备不支持该视频的解码"
}
