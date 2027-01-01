package com.me.ubox.player

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.view.Surface
import com.me.ubox.data.Ctx
import com.me.ubox.data.Http
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * mpv (libmpv) 内核, 实现 [PlayerEngine]. 需要 [MpvDecoder] 组件先就绪.
 *
 * 进程内单会话: mpv-android 的 libplayer.so 把 mpv 句柄放在全局 (g_mpv),
 * 一个进程同一时刻只有一个可用实例. 点播/直播/投屏三个 ViewModel 各自持有
 * [MpvEngine], 通过"持有权"协调:
 *   - [open] 时抢占会话 ([claimSession]), 上一个持有者被静默标记失去;
 *   - 失去持有权的引擎所有操作变 no-op, 下次 [open] 会重新抢占;
 *   - [release] (onCleared) 时若持有会话则销毁.
 *
 * 因此 mpv 内核下"点播页 ↔ 直播页"切换后需要重新触发播放 (点播放/选集/换台)
 * 才会恢复画面, 这与 ExoPlayer 各页独立实例的行为不同, 属于单句柄架构的固有限制.
 *
 * 错误/结束判定 (libmpv 的 END_FILE 事件不带 reason, 用属性区分):
 *   - "eof-reached"=true          → 正常播完 → onEnded;
 *   - "idle-active"=true 且在加载 → onError (无法加载该地址);
 *   - "idle-active"=true 且在播放 → onError (播放中断);
 *   - stop() 引发的 idle          → 抑制 (stopping 标记).
 */
class MpvEngine(private val live: Boolean = false) : PlayerEngine {

    companion object {
        /** 播放失败统一错误码 (mpv 不提供细分错误码, 经由事件线程上报). */
        const val ERROR_PLAYBACK = -1001

        /** 当前持有 mpv 会话的引擎. */
        @Volatile
        private var owner: MpvEngine? = null

        /** mpv 会话是否已创建 (MPVLib.create + init). */
        @Volatile
        private var sessionCreated = false

        /** 本会话是否已注册过属性观察 (观察随句柄销毁失效, 重建后需重新注册). */
        @Volatile
        private var sessionObserved = false

        /** 会话生命周期锁: libplayer.so 的 JNI 入口一旦在错误状态下被调用就 **exit(1)** 杀进程
         * (die() 不是异常, 无法捕获), 所以 create/init/destroy/attachSurface 必须串行,
         * 杜绝 "claimSession 进行中另一线程 attachSurface" 这类 CHECK_MPV_INIT 死法.
         * 注意锁内绝不触发 listener 回调 (事件线程的 observer 回调也不需要拿这把锁).
         */
        private val sessionLock = Any()

        /** 加载序号: stop() / 下一次 open() 都会自增, 使仍在途的 HLS 快照回调作废. */
        @Volatile
        private var loadSeq = 0

        /** 当前会话的渲染路径是否为 mediacodec_embed 直渲 (vo/hwdec 可运行时切换, mpv 自动重建 VO). */
        @Volatile
        private var renderEmbed = false

        /** gpu 渲染路径报过错 (log 观察到 "OpenGL error"): 该设备的 gpu 路径不可用. */
        @Volatile
        private var gpuBroken = false

        /** 最近一次 loadfile 的地址 (看门狗切换渲染路径后干净重载用). */
        @Volatile
        private var lastLoadUrl: String? = null

        /** 切换渲染路径: embed=true 走 mediacodec_embed 直渲 (完全不经过 GL), false 走 vo=gpu. */
        private fun applyRenderMode(embed: Boolean) {
            renderEmbed = embed
            MPVLib.setPropertyString("vo", if (embed) "mediacodec_embed,gpu" else "gpu")
            MPVLib.setPropertyString("hwdec", if (embed) "mediacodec-embed" else "mediacodec")
        }
    }

    override var listener: PlayerListener? = null

    private var surface: Surface? = null

    /** 是否持有会话 (非持有者一切操作 no-op). */
    private var owned = false

    /** 应用在后台时拒绝一切起播. */
    private var background = false

    private var pauseFlag = true
    private var eof = false
    private var idle = true

    /** 当前媒体项是否已回调过 onReady. */
    private var ready = false

    /** open() 之后、FILE_LOADED 之前为 true (用于区分"加载失败"与"播放中断"). */
    private var pendingLoad = false

    /** stop() 后置位: 由此引发的 idle/END_FILE 不算错误, 下次 open() 复位. */
    private var stopping = false

    /** 本媒体项是否已上报过错误 (去重). */
    private var errorReported = false

    /** 当前媒体项的视频输出是否已确认正常 (看门狗 [scheduleVideoCheck] 判定). */
    private var videoOk = false

    /** 当前媒体项是否已重试过另一条渲染路径. */
    private var renderRetried = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var durationSec = 0.0

    @Volatile
    private var cacheSec = 0.0

    @Volatile
    private var vidW = 0

    @Volatile
    private var vidH = 0

    @Volatile
    private var vidRotate = 0

    @Volatile
    private var vidAspect = 0.0

    // ---- 滑动窗口流 (无 EXT-X-ENDLIST 的 HLS, mpv 判为 live) 的进度处理 ----
    // 这类源 (典型: 芒果TV系伪直播) 的播放列表只暴露一个几秒长的小窗口, mpv 的
    // duration 恒为窗口长度, time-pos 随窗口滚动周期性回跳归零. 处理:
    //   - 检测到 time-pos 回跳且 duration 是窗口级小值 → 标记 [liveLike];
    //   - liveLike 下 duration 上报 0 (未知), 与 ExoEngine 对 media3 live 流
    //     (TIME_UNSET → 0) 的行为完全一致, 进度条显示"已播时长 + 0:00";
    //   - 位置做单调聚合 (time-pos 回跳时累计补偿), 上层看到持续递增的已播时长.
    // 正常点播 time-pos 单调且 duration 是完整片长, 两个分支都不触发, 行为与直接读 mpv 一致.
    private val posLock = Any()
    private var posOffset = 0.0
    private var lastRawPos = 0.0

    /** 滑动窗口伪直播流: duration 不可信, 上报 0. 每个媒体项独立判定. */
    private var liveLike = false

    /** 用户 seek 后的宽限期截止 (elapsedRealtime): 期内回跳是 seek 的正常表现, 不补偿. */
    private var seekGraceUntil = 0L

    /** 聚合后的绝对位置 (秒); 属性暂不可用时保持上次值. 调用方须持 [posLock] 或容忍近似值. */
    private fun aggregatePosLocked(): Double = lastRawPos + posOffset

    private fun updateRawPosLocked(raw: Double) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now >= seekGraceUntil && raw < lastRawPos - 1.5) {
            posOffset += lastRawPos
            // 回跳 + duration 是窗口级小值 (< 5min) → 滑动窗口伪直播, duration 作废.
            // 完整片长已知的流出现回跳 (TS 时间戳断裂) 时保持聚合, duration 仍然可信.
            if (durationSec in 1.0..300.0) liveLike = true
        }
        lastRawPos = raw
    }

    // ---------------------------------------------------------------- 事件

    private val observer = object : MPVLib.EventObserver {
        override fun eventProperty(property: String) {}

        override fun eventProperty(property: String, value: Long) {
            when (property) {
                "video-params/w" -> { vidW = value.toInt(); reportVideoSize() }
                "video-params/h" -> { vidH = value.toInt(); reportVideoSize() }
                "video-params/rotate" -> { vidRotate = value.toInt(); reportVideoSize() }
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            when (property) {
                "pause" -> {
                    pauseFlag = value
                    listener?.onPlayingChanged(isPlayingNow())
                }
                "eof-reached" -> {
                    eof = value
                    if (value) {
                        listener?.onPlayingChanged(false)
                        listener?.onEnded()
                    }
                }
                "idle-active" -> {
                    idle = value
                    if (value) onIdle()
                }
                "paused-for-cache" -> listener?.onBuffering(value)
            }
        }

        override fun eventProperty(property: String, value: Double) {
            when (property) {
                "duration" -> durationSec = value
                "demuxer-cache-time" -> cacheSec = value
                "video-params/aspect" -> { vidAspect = value; reportVideoSize() }
            }
        }

        override fun eventProperty(property: String, value: String) {}

        override fun event(eventId: Int) {
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    pendingLoad = false
                    listener?.onBuffering(false)
                    if (!ready) {
                        ready = true
                        listener?.onReady()
                    }
                    scheduleVideoCheck(loadSeq)
                }
                MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN -> {
                    // 会话被外部销毁 (理论上只有 release 路径), 当作失去持有权处理.
                    owned = false
                }
            }
        }
    }

    /** 进入 idle: 加载失败 / 播放中断 (正常播完与主动 stop 已被 eof / stopping 排除). */
    private fun onIdle() {
        if (!owned || stopping || eof || errorReported) return
        errorReported = true
        listener?.onBuffering(false)
        listener?.onError(
            ERROR_PLAYBACK,
            if (pendingLoad) "播放失败: mpv 无法加载该地址" else "播放失败: 播放中断",
        )
    }

    /**
     * 视频输出看门狗: FILE_LOADED 后 4s 检查视频输出是否就绪. mpv 的 VO/解码链路失败时
     * 不报错, 而是静默禁掉视频轨继续放音频 (表现即"黑屏有声"). 判定:
     *   - has-video: 无视频轨的源直接通过;
     *   - vo-configured: 视频输出成功初始化;
     *   - hwdec-current: 必须是 MediaCodec 系硬解 —— 与 ExoPlayer 的输出链路对齐;
     *     软解帧在"虚报 GLES 版本"的设备上 gpu 路径同样画不出来;
     *   - gpu 渲染报过 OpenGL error (gpuBroken) 时判定失败.
     * 失败 → 切换另一条渲染路径并 **干净重载** (mpv 的 vo/hwdec 运行时切换会导致解码器
     * 与 VO 重配乱序: "Unsupported hwdec" / "Failed to create HW uploader", 必须整段
     * loadfile 重新初始化); 再失败 → 上报错误提示切换 Exo 内核.
     */
    private fun scheduleVideoCheck(seq: Int) {
        scope.launch {
            delay(4000)
            var retry = false
            var fail = false
            synchronized(sessionLock) {
                if (owned && !stopping && !eof && !errorReported && seq == loadSeq) {
                    val voCfg = MPVLib.getPropertyBoolean("vo-configured") == true
                    val hw = MPVLib.getPropertyString("hwdec-current")
                    val hasVideo = MPVLib.getPropertyBoolean("has-video")
                    videoOk = (hasVideo == false) ||
                        (voCfg && hw != null && hw.startsWith("mediacodec") && !(gpuBroken && !renderEmbed))
                    PlayerLog.write(
                        "ubox-mpv",
                        "video check: mode=${if (renderEmbed) "embed" else "gpu"} configured=$voCfg " +
                            "hwdec=$hw hasVideo=$hasVideo gpuBroken=$gpuBroken ok=$videoOk",
                    )
                    if (!videoOk && !renderRetried) {
                        renderRetried = true
                        val url = lastLoadUrl
                        if (url != null) {
                            applyRenderMode(!renderEmbed)
                            // 从当前位置续播 ("start" 选项作用于下一次 loadfile; 下一次 open() 会按请求重设).
                            val pos = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                            MPVLib.setPropertyString("start", if (pos > 1.0) "$pos" else "0")
                            pendingLoad = true
                            MPVLib.command(arrayOf("loadfile", url, "replace"))
                            retry = true
                        } else {
                            fail = true
                        }
                    } else if (!videoOk) {
                        fail = true
                    }
                }
            }
            if (retry) {
                scheduleVideoCheck(seq)
            } else if (fail) {
                errorReported = true
                listener?.onBuffering(false)
                listener?.onError(ERROR_PLAYBACK, "播放失败: mpv 视频输出在本机不可用, 请切换 Exo 内核")
            }
        }
    }

    /** 视频参数变化 → 上报尺寸 (语义与 ExoEngine 对齐: 编码宽高 + 旋转角 + 像素宽高比). */
    private fun reportVideoSize() {
        val w = vidW
        val h = vidH
        if (w <= 0 || h <= 0) return
        // video-params/aspect 是显示宽高比 (DAR): PAR = DAR * h / w, 与 Exo 的 pixelWidthHeightRatio 对齐.
        val par = if (vidAspect > 0f) (vidAspect * h / w).toFloat() else 1f
        listener?.onVideoSize(
            w,
            h,
            if (par > 0f) par else 1f,
            if (vidRotate == 90 || vidRotate == 270) vidRotate else 0,
        )
    }

    private fun isPlayingNow(): Boolean = owned && !pauseFlag && !eof && !idle

    // ---------------------------------------------------------------- 会话

    /** 抢占 mpv 会话 (open 时调用). 会话不存在则创建; 已存在则复用并停掉上一个的内容. */
    private fun claimSession() {
        synchronized(sessionLock) {
            if (owned) return
            owner?.takeIf { it !== this }?.lose()
            owner = this
            owned = true
            MPVLib.removeObserver(observer)
            MPVLib.addObserver(observer)
            if (!sessionCreated) {
                MPVLib.create(Ctx.app)
                // 渲染路径: 所有设备一律 mediacodec_embed 直渲起播 (MediaCodec 直接输出到
                // wid 的 Surface, 与 ExoPlayer 的输出链路完全一致, 完全不经过 GL).
                // 不信任设备自报的 GLES 能力: 实测 ROM 虚报 (报 GLES 3.2 的盒子 gpu 路径
                // 渲染直接 "OpenGL error OUT_OF_MEMORY" → 黑屏有声). embed 失败时由看门狗
                // 干净重载切到 gpu; gpu 再报渲染错误 (gpuBroken) 则判定失败.
                val gles = (Ctx.app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                    ?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
                val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: ""
                gpuBroken = false
                PlayerLog.write(
                    "ubox-mpv",
                    "GLES ${gles shr 16}.${gles and 0xffff}, abi=$abi → vo=mediacodec_embed (embed-first)",
                )
                applyRenderMode(true)
                MPVLib.setOptionString("gpu-context", "android")
                MPVLib.setOptionString("opengl-es", "yes")
                MPVLib.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
                MPVLib.setOptionString("ao", "audiotrack,opensles")
                MPVLib.setOptionString("osc", "no")
                // stop/播完后回到 idle 而不是退出, 等下一次 loadfile.
                MPVLib.setOptionString("idle", "yes")
                // 网络: 对齐 OkHttp 数据源的 trust-all 行为 (TVBox 自签/证书链不全的片源).
                MPVLib.setOptionString("tls-verify", "no")
                MPVLib.setOptionString("network-timeout", "30")
                MPVLib.setOptionString("cache", "yes")
                // mpv 内部日志 (create 已设 msg-level=all=v): INFO 及以上级别落盘 engine.log
                // (设置页"查看引擎日志"), TV 盒子上无 adb 也能排查; V/DEBUG/TRACE 直接丢弃防刷屏.
                MPVLib.addLogObserver(object : MPVLib.LogObserver {
                    override fun logMessage(prefix: String, level: Int, text: String) {
                        if (level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_INFO) {
                            PlayerLog.write("mpv", "[$prefix] $text")
                            // gpu 渲染报错 (虚报 GLES 的设备: "OpenGL error OUT_OF_MEMORY" → 黑屏):
                            // 标记 gpu 不可用, 看门狗判定失败并回到 embed 直渲.
                            if (!renderEmbed && text.contains("OpenGL error")) {
                                gpuBroken = true
                                PlayerLog.write("ubox-mpv", "gpu render error detected → mark gpuBroken")
                            }
                        }
                    }
                })
                MPVLib.init()
                sessionCreated = true
                sessionObserved = false
            }
            // 注意: 这里不能发 stop 压制上一个持有者的内容 —— stop 引发的 idle 事件是
            // 异步到达的, 会赶在 open() 的 loadfile 之后触发"加载失败"误报.
            // open() 的 loadfile replace 本身就会顶掉旧内容.
            // 直播低延迟: 小读-ahead + 小 demuxer 缓存.
            // 点播: 保持 mpv 默认缓冲 (readahead / demuxer-max-bytes 默认值就是为点播设计的);
            // 限制 readahead 会让 HLS 源频繁欠载, 表现为每隔几秒卡一下.
            if (live) {
                MPVLib.setPropertyString("demuxer-readahead-secs", "1")
                MPVLib.setPropertyString("demuxer-max-bytes", "33554432")
            }
            if (!sessionObserved) {
                listOf(
                    "pause" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
                    "eof-reached" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
                    "idle-active" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
                    "paused-for-cache" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
                    "duration" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
                    "demuxer-cache-time" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
                    "video-params/aspect" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
                    "video-params/w" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
                    "video-params/h" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
                    "video-params/rotate" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
                ).forEach { (p, f) -> MPVLib.observeProperty(p, f) }
                sessionObserved = true
            }
            surface?.let { MPVLib.attachSurface(it) }
            // 暂停意图跟随 mpv 实际状态 (上一个持有者可能停在暂停; mpv 的 pause 跨 loadfile 保持).
            MPVLib.getPropertyBoolean("pause")?.let { pauseFlag = it }
        }
    }

    /** 失去持有权 (被其他引擎抢占): 停止上报, 标记复位, 等待下次 open 重新抢占. */
    private fun lose() {
        if (!owned) return
        owned = false
        MPVLib.removeObserver(observer)
        pauseFlag = true
        eof = false
        idle = true
        ready = false
        pendingLoad = false
        stopping = false
        errorReported = false
        videoOk = false
        renderRetried = false
        durationSec = 0.0
        cacheSec = 0.0
        synchronized(posLock) {
            posOffset = 0.0
            lastRawPos = 0.0
            liveLike = false
        }
        listener?.onBuffering(false)
        listener?.onPlayingChanged(false)
    }

    // ---------------------------------------------------------------- PlayerEngine

    override val isPlaying: Boolean get() = isPlayingNow()

    override val currentPosition: Long
        get() = if (!owned) 0L else synchronized(posLock) {
            val raw = MPVLib.getPropertyDouble("time-pos")
            if (raw != null) updateRawPosLocked(raw)
            (aggregatePosLocked() * 1000).toLong().coerceAtLeast(0L)
        }

    override val duration: Long
        get() = if (!owned || liveLike) 0L else (durationSec * 1000).toLong().coerceAtLeast(0L)

    override val bufferedPosition: Long
        get() = if (!owned) 0L else synchronized(posLock) {
            ((cacheSec + posOffset) * 1000).toLong().coerceAtLeast(0L)
        }

    override val wantsPlay: Boolean get() = owned && !pauseFlag

    override fun setSurface(surface: Surface?) {
        this.surface = surface
        if (!owned) return
        synchronized(sessionLock) {
            if (surface != null) MPVLib.attachSurface(surface) else MPVLib.detachSurface()
        }
    }

    override fun setForeground(foreground: Boolean) {
        background = !foreground
        if (background && owned && !pauseFlag) MPVLib.setPropertyBoolean("pause", true)
    }

    override fun open(request: PlayRequest) {
        claimSession()
        synchronized(posLock) {
            posOffset = 0.0
            lastRawPos = 0.0
            liveLike = false
            seekGraceUntil = 0L
        }
        ready = false
        eof = false
        pendingLoad = true
        stopping = false
        errorReported = false
        videoOk = false
        renderRetried = false
        durationSec = 0.0
        cacheSec = 0.0
        listener?.onBuffering(true)
        // HTTP 头: UA 单独走 user-agent 属性 (无 UA 头时给默认值, 对齐 OkHttp 数据源);
        // 其余头拼进 http-header-fields (逗号分隔的 "Key: Value" 列表).
        val ua = request.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?: Http.DEFAULT_UA
        MPVLib.setPropertyString("user-agent", ua)
        val rest = request.headers.filterKeys { !it.equals("User-Agent", true) }
        MPVLib.setPropertyString(
            "http-header-fields",
            if (rest.isEmpty()) "" else rest.entries.joinToString(",") { "${it.key}: ${it.value}" },
        )
        // 起始位置: "start" 选项作用于下一次 loadfile (seek 进度秒级精度足够).
        MPVLib.setPropertyString("start", if (request.startMs > 0) "${request.startMs / 1000.0}" else "0")
        // HLS 先做播放列表静态化 (MpvHls): 服务器对 ffmpeg 指纹的请求常返回降级滑动窗口
        // (mpv 判为 live: duration=窗口长度, time-pos 回跳), 而 OkHttp/Exo 拿到完整 VOD 列表.
        // 非直播引擎才处理; 失败/非 HLS/真直播 → 原地址直载, 行为与直连一致.
        val seq = ++loadSeq
        val onLoad = { finalUrl: String ->
            synchronized(sessionLock) {
                if (owned && seq == loadSeq) {
                    lastLoadUrl = finalUrl
                    MPVLib.command(arrayOf("loadfile", finalUrl, "replace"))
                }
            }
        }
        if (live) {
            onLoad(request.url)
        } else {
            MpvHls.prepare(request.url, ua, rest, onLoad)
        }
    }

    override fun play() {
        if (!background && owned) MPVLib.setPropertyBoolean("pause", false)
    }

    override fun pause() {
        if (owned) MPVLib.setPropertyBoolean("pause", true)
    }

    override fun stop() {
        if (!owned) return
        stopping = true
        pendingLoad = false
        ready = false
        eof = false
        loadSeq++ // 使仍在途的 HLS 快照回调作废, 防止 stop 后又冒出一次 loadfile.
        MPVLib.command(arrayOf("stop"))
        listener?.onBuffering(false)
    }

    override fun seekTo(ms: Long) {
        if (!owned) return
        synchronized(posLock) {
            // 上层给的是聚合绝对位置; mpv 只认窗口内的 raw 位置, 做反变换.
            val raw = ms / 1000.0 - posOffset
            if (raw < 0) return
            seekGraceUntil = android.os.SystemClock.elapsedRealtime() + 4000
            MPVLib.command(arrayOf("seek", "$raw", "absolute"))
        }
    }

    override fun setSpeed(speed: Float) {
        if (!owned) return
        MPVLib.setPropertyDouble("speed", speed.toDouble())
    }

    override fun release() {
        lose()
        synchronized(sessionLock) {
            if (owner === this) {
                owner = null
                if (sessionCreated) {
                    MPVLib.destroy()
                    sessionCreated = false
                    sessionObserved = false
                }
            }
        }
    }

    override fun describe(): String = if (live) "mpv (直播档)" else "mpv"
}
