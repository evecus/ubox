package com.me.ubox.player

import android.view.Surface
import com.me.ubox.data.Http
import tv.danmaku.ijk.media.player.AbstractMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaPlayer

/**
 * IJK (ijkplayer) 内核.
 *
 * 硬解/软解由 [DecoderPrefs] 四档设置决定 (IJK硬解/IJK软解): 硬解走 MediaCodec
 * (mediacodec=1 组), 软解走内置 FFmpeg (mediacodec=0 组). 通用/直播参数对齐 NovaTV.
 *
 * 换媒体项时重建内核实例 (对照 NovaTV VideoView 每次播放都重建): ijk 的
 * option 只在 prepare 前生效, reset 后不完整保留, 重建是最可靠的路径.
 */
class IjkEngine(private val live: Boolean = false) : PlayerEngine {

    private val hw: Boolean = DecoderPrefs.current == DecoderPrefs.IJK_HW

    private var player: IjkMediaPlayer? = null

    private var surface: Surface? = null

    /** 应用在后台时拒绝一切起播 (对照 ExoEngine 的 playWhenReady 语义). */
    private var background = false

    /** 用户要播放 (open 后 start; ijk 无 playWhenReady, 自己记账). */
    private var playRequested = false

    private var ready = false

    private var speed = 1f

    /** 缓冲进度 (0-100, 来自 MEDIA_BUFFERING_UPDATE). */
    private var bufferPercent = 0

    /** 元数据旋转角 (MEDIA_INFO_VIDEO_ROTATION_CHANGED). */
    private var rotation = 0

    /** 最近一次上报的视频尺寸 (旋转角晚到时按此重报, 语义对齐 ExoEngine). */
    private var lastW = 0
    private var lastH = 0
    private var lastSar = 1f

    override var listener: PlayerListener? = null

    override val isPlaying: Boolean
        get() = try {
            ready && player?.isPlaying() == true
        } catch (_: Exception) {
            false
        }

    override val currentPosition: Long
        get() = try {
            player?.getCurrentPosition()?.coerceAtLeast(0L) ?: 0L
        } catch (_: Exception) {
            0L
        }

    override val duration: Long
        get() = try {
            player?.getDuration()?.coerceAtLeast(0L) ?: 0L
        } catch (_: Exception) {
            0L
        }

    override val bufferedPosition: Long
        get() = duration * bufferPercent / 100

    override val wantsPlay: Boolean get() = playRequested

    init {
        rebuild()
    }

    /** 创建并挂好监听的新内核 (初始化/换媒体项共用). 必须在主线程调用. */
    private fun rebuild() {
        player?.release()
        val mp = IjkMediaPlayer()
        player = mp

        IjkMediaPlayer.native_setLogLevel(IjkMediaPlayer.IJK_LOG_SILENT)
        applyOptions(mp)

        mp.setOnPreparedListener { onPrepared() }
        mp.setOnCompletionListener { listener?.onEnded() }
        mp.setOnBufferingUpdateListener { _, percent -> bufferPercent = percent }
        mp.setOnInfoListener { _, what, extra -> onInfo(what, extra) }
        mp.setOnErrorListener { _, what, extra -> onError(what, extra) }
        // 视频尺寸上报 (与 ExoEngine 同契约): 不上报上层会按"比例未知"把 Surface 收成
        // 1dp 占位 → 画面渲染在几个像素里, 表现为黑屏但有声音.
        mp.setOnVideoSizeChangedListener { _, w, h, sarNum, sarDen ->
            if (w > 0 && h > 0) {
                lastW = w
                lastH = h
                val sar = if (sarNum > 0 && sarDen > 0) sarNum.toFloat() / sarDen else 1f
                lastSar = if (sar > 0f) sar else 1f
                reportVideoSize()
            }
        }
        mp.setSurface(surface)
        mp.setSpeed(speed)
    }

    // ---------------- 选项 (对照 NovaTV ApiConfig.defaultIJKADS + IjkMediaPlayer 包装层) ----------------

    private fun applyOptions(mp: IjkMediaPlayer) {
        // 通用
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-rangeupport", 0)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "fflags", "fastseek")
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "reconnect", 1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 0)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 15728640)

        // 硬解 / 软解分组: 唯一差别是 mediacodec 系列开关
        val mc = if (hw) 1L else 0L
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", mc)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", mc)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", mc)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", mc)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", mc)

        // NovaTV 包装层: RV32 输出利于 SurfaceFlinger 合成 (弹幕层叠加场景)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-fps", 30)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "overlay-format", IjkMediaPlayer.SDL_FCC_RV32.toLong())
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "subtitle", 1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_clear", 1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_timeout", -1)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "safe", 0)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "protocol_whitelist", PROTOCOL_WHITELIST)

        // 点播/直播
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max_cached_duration", 3000)
        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "threads", "2")
        if (live) {
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "flush_packets", 1)
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "min-frames", 2)
        } else {
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "infbuf", 0)
        }
    }

    private fun applyStreamOptions(mp: IjkMediaPlayer, url: String) {
        val lower = url.lowercase()
        if (lower.startsWith("rtsp://") || lower.startsWith("udp://") || lower.startsWith("rtp://")) {
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "infbuf", 1)
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_transport", "tcp")
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rtsp_flags", "prefer_tcp")
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 512 * 1000)
            mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 2 * 1000 * 1000)
        }
    }

    private fun applyHeaders(mp: IjkMediaPlayer, headers: Map<String, String>) {
        var userAgent: String? = null
        var hasAccept = false
        val rest = LinkedHashMap<String, String>()
        for ((key, value) in headers) {
            if (key.isEmpty() || value.isBlank()) continue
            if (key.equals("User-Agent", ignoreCase = true)) {
                userAgent = value.trim()
            } else {
                if (key.equals("Accept", ignoreCase = true)) hasAccept = true
                rest[key] = value.trim()
            }
        }
        if (userAgent.isNullOrEmpty()) userAgent = Http.DEFAULT_UA
        if (!hasAccept) rest["Accept"] = DEFAULT_ACCEPT

        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent", userAgent)
        val sb = StringBuilder()
        for ((key, value) in rest) sb.append(key).append(": ").append(value).append("\r\n")
        if (sb.isNotEmpty()) mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "headers", sb.toString())
    }

    // ---------------- 事件翻译 ----------------

    private fun onPrepared() {
        ready = true
        listener?.onBuffering(false)
        listener?.onReady()
        // start-on-prepared=1 时 ijk 起播即自动 start: 用户没要求播就立刻压回暂停
        if (playRequested && !background) {
            safe { player?.start() }
        } else {
            playRequested = false
            safe { player?.pause() }
        }
    }

    private fun onInfo(what: Int, extra: Int): Boolean {
        when (what) {
            AbstractMediaPlayer.MEDIA_INFO_BUFFERING_START -> listener?.onBuffering(true)
            AbstractMediaPlayer.MEDIA_INFO_BUFFERING_END -> listener?.onBuffering(false)
            AbstractMediaPlayer.MEDIA_INFO_VIDEO_ROTATION_CHANGED -> {
                rotation = extra
                // 旋转角可能晚于尺寸事件到达: 拿到后重报一次, 保证上层比例一次算对.
                reportVideoSize()
            }
        }
        return true
    }

    private fun reportVideoSize() {
        if (lastW <= 0 || lastH <= 0) return
        // 与 ExoEngine 同契约: 90/270 时上层互换宽高后按旋转后画面算比例.
        val rot = if (rotation == 90 || rotation == 270) rotation else 0
        listener?.onVideoSize(lastW, lastH, lastSar, rot)
    }

    private fun onError(what: Int, extra: Int): Boolean {
        listener?.onBuffering(false)
        val kernel = "IJK" + if (hw) "硬解" else "软解"
        val hint = when (what) {
            AbstractMediaPlayer.MEDIA_ERROR_IO -> "网络/文件读取失败"
            AbstractMediaPlayer.MEDIA_ERROR_MALFORMED -> "数据流格式错误"
            AbstractMediaPlayer.MEDIA_ERROR_UNSUPPORTED -> "编码格式不支持"
            else -> null
        }
        val message = "播放失败: $kernel${if (hint != null) " ($hint)" else ""} (错误码 $what/$extra)"
        android.util.Log.w("IjkEngine", "play error what=$what extra=$extra")
        listener?.onError(what, message)
        // 返回 true: 事件已处理, 不要再触发 onCompletion
        return true
    }

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // ijk 状态机限制 (未就绪/已停止) 或 IO 失败; 播放错误走 onError 事件, 这里只兜底
        }
    }

    // ---------------- PlayerEngine ----------------

    override fun setSurface(surface: Surface?) {
        this.surface = surface
        safe { player?.setSurface(surface) }
    }

    override fun open(request: PlayRequest) {
        ready = false
        bufferPercent = 0
        rotation = 0
        lastW = 0
        lastH = 0
        lastSar = 1f
        // 重建内核: option 只在 prepare 前生效
        rebuild()
        val mp = player ?: return
        applyStreamOptions(mp, request.url)
        applyHeaders(mp, request.headers)
        safe { mp.setDataSource(request.url) }
        safe { mp.prepareAsync() }
    }

    override fun play() {
        if (background) return
        playRequested = true
        if (ready) safe { player?.start() }
    }

    override fun pause() {
        playRequested = false
        if (ready) safe { player?.pause() }
    }

    override fun stop() {
        ready = false
        safe { player?.stop() }
    }

    override fun seekTo(ms: Long) {
        if (ready) safe { player?.seekTo(ms) }
    }

    override fun setSpeed(value: Float) {
        speed = value
        safe { player?.setSpeed(value) }
    }

    override fun setForeground(foreground: Boolean) {
        background = !foreground
        if (background) pause()
    }

    override fun release() {
        safe { player?.release() }
        player = null
        ready = false
    }

    override fun describe(): String = "IJK · " + if (hw) "硬解" else "软解"

    private companion object {

        /** 对照 NovaTV IjkMediaPlayer 包装层的 protocol_whitelist. */
        const val PROTOCOL_WHITELIST =
            "ijkio,ffio,async,cache,crypto,file,dash,http,https,ijkhttphook,ijkinject,ijklivehook," +
                "ijklongurl,ijksegment,ijktcphook,pipe,rtp,tcp,tls,udp,ijkurlhook,data"

        const val DEFAULT_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp," +
                "image/apng,*/*;q=0.8,application/json;q=0.9"
    }
}
