package tv.danmaku.ijk.media.player

import android.graphics.Rect
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.util.Log
import android.view.Surface
import java.lang.ref.WeakReference
import java.util.ArrayList
import java.util.Locale
import tv.danmaku.ijk.media.player.annotations.AccessedByNative
import tv.danmaku.ijk.media.player.annotations.CalledByNative
import tv.danmaku.ijk.media.player.misc.IAndroidIO
import tv.danmaku.ijk.media.player.misc.IMediaDataSource
import tv.danmaku.ijk.media.player.pragma.DebugLog

/**
 * ijkplayer Java 层封装 (对照原版 IjkMediaPlayer.java / NovaTV player 模块).
 *
 * JNI 契约 (不可改动, native 侧按名字/签名注册与回调):
 *  - 字段: [mNativeMediaPlayer] [mNativeMediaDataSource] [mNativeAndroidIO];
 *  - 静态方法: postEventFromNative / onNativeInvoke / onSelectCodec (native 回调),
 *    native_init / native_setup / native_finalize / native_profileBegin /
 *    native_profileEnd / native_setLogLevel / native_setReqLevel / native_setDot /
 *    _getColorFormatName (静态 native);
 *  - 实例方法: _setDataSource / _setDataSourceFd / _setAndroidIOCallback /
 *    _setVideoSurface / _prepareAsync / _start / _stop / _pause / isPlaying /
 *    getCurrentPosition / getDuration / _release / _reset / setVolume /
 *    getAudioSessionId / _setOption / _getVideoCodecInfo / _getAudioCodecInfo /
 *    _getMediaMeta / _setLoopCount / _getLoopCount / _getPropertyFloat /
 *    _setPropertyFloat / _getPropertyLong / _setPropertyLong /
 *    _setStreamSelected / _setFrameAtTime (实例 native).
 *
 * 与原版的差异 (ubox 裁剪):
 *  - so 不打进 APK: 加载统一走 [IjkLibLoader] 自定义实现 (com.me.ubox.player.IjkCore),
 *    默认 loader 保留 System.loadLibrary 原语义;
 *  - 删除 SurfaceHolder/WakeLock 体系 (ubox 只用 Surface), Context/Uri/FileDescriptor
 *    数据源与轨道选择 API (getTrackInfo/selectTrack 等), MediaInfo/getMediaInfo.
 */
class IjkMediaPlayer : AbstractMediaPlayer {

    constructor() : this(null)

    /** [libLoader] 为 null 时走默认 System.loadLibrary (要求 so 已打进 APK). */
    constructor(libLoader: IjkLibLoader?) {
        initPlayer(libLoader)
    }

    private fun initPlayer(libLoader: IjkLibLoader?) {
        loadLibrariesOnce(libLoader)
        initNativeOnce()

        // 消息回调挂在创建线程的 Looper 上; 播放器都在主线程创建.
        val looper = Looper.myLooper() ?: Looper.getMainLooper()
        mEventHandler = EventHandler(this, looper)

        // native_setup 只保留弱引用, 防止 native 侧强持导致实例泄漏.
        native_setup(WeakReference(this))
    }

    // ---------------- JNI 字段 ----------------

    @AccessedByNative
    private var mNativeMediaPlayer: Long = 0

    @AccessedByNative
    private var mNativeMediaDataSource: Long = 0

    @AccessedByNative
    private var mNativeAndroidIO: Long = 0

    @AccessedByNative
    private var mNativeSurfaceTexture: Int = 0

    @AccessedByNative
    private var mListenerContext: Int = 0

    private var mEventHandler: EventHandler? = null

    private var mVideoWidth: Int = 0
    private var mVideoHeight: Int = 0
    private var mVideoSarNum: Int = 0
    private var mVideoSarDen: Int = 0

    private var mDataSource: String? = null

    // ---------------- 实例 native 方法 ----------------

    private external fun _setFrameAtTime(imgCachePath: String, startTime: Long, endTime: Long, num: Int, imgDefinition: Int)

    private external fun _setVideoSurface(surface: Surface?)

    private external fun _setDataSource(path: String, keys: Array<String>?, values: Array<String>?)

    private external fun _setDataSourceFd(fd: Int)

    private external fun _setDataSource(mediaDataSource: IMediaDataSource)

    private external fun _setAndroidIOCallback(androidIO: IAndroidIO)

    external fun _prepareAsync()

    private external fun _start()

    private external fun _stop()

    private external fun _pause()

    private external fun _release()

    private external fun _reset()

    private external fun _setLoopCount(loopCount: Int)

    private external fun _getLoopCount(): Int

    external fun isPlaying(): Boolean

    external fun seekTo(msec: Long)

    external fun getCurrentPosition(): Long

    external fun getDuration(): Long

    private external fun _getPropertyFloat(property: Int, defaultValue: Float): Float

    private external fun _setPropertyFloat(property: Int, value: Float)

    private external fun _getPropertyLong(property: Int, defaultValue: Long): Long

    private external fun _setPropertyLong(property: Int, value: Long)

    external fun setVolume(leftVolume: Float, rightVolume: Float)

    external fun getAudioSessionId(): Int

    private external fun _getVideoCodecInfo(): String?

    private external fun _getAudioCodecInfo(): String?

    private external fun _setOption(category: Int, name: String, value: String)

    private external fun _setOption(category: Int, name: String, value: Long)

    external fun _getMediaMeta(): Bundle?

    private external fun _setStreamSelected(stream: Int, select: Boolean)

    private external fun native_message_loop(ijkMediaPlayerThis: Any?)

    // ---------------- 数据源 ----------------

    fun setDataSource(path: String) {
        mDataSource = path
        _setDataSource(path, null, null)
    }

    /** http 头以 "key: value\r\n" 拼接后经 OPT_CATEGORY_FORMAT "headers" 注入. */
    fun setDataSource(path: String, headers: Map<String, String>?) {
        if (!headers.isNullOrEmpty()) {
            val sb = StringBuilder()
            for ((key, value) in headers) {
                if (key.isEmpty() || value.isNullOrEmpty()) continue
                sb.append(key).append(": ").append(value).append("\r\n")
            }
            if (sb.isNotEmpty()) setOption(OPT_CATEGORY_FORMAT, "headers", sb.toString())
        }
        setDataSource(path)
    }

    override fun setDataSource(mediaDataSource: IMediaDataSource) {
        _setDataSource(mediaDataSource)
    }

    fun setAndroidIOCallback(androidIO: IAndroidIO) {
        _setAndroidIOCallback(androidIO)
    }

    fun getDataSource(): String? = mDataSource

    // ---------------- 播放控制 ----------------

    fun prepareAsync() {
        _prepareAsync()
    }

    fun start() {
        _start()
    }

    fun stop() {
        _stop()
    }

    fun pause() {
        _pause()
    }

    fun setSurface(surface: Surface?) {
        _setVideoSurface(surface)
    }

    fun release() {
        resetListeners()
        _release()
    }

    fun reset() {
        _reset()
        // 丢弃还在排队的旧事件, 避免旧媒体的回调串到新媒体.
        mEventHandler?.removeCallbacksAndMessages(null)
        mVideoWidth = 0
        mVideoHeight = 0
    }

    /** @param looping true = 循环播放. */
    fun setLooping(looping: Boolean) {
        val loopCount = if (looping) 0 else 1
        setOption(OPT_CATEGORY_PLAYER, "loop", loopCount.toLong())
        _setLoopCount(loopCount)
    }

    fun isLooping(): Boolean = _getLoopCount() != 1

    // ---------------- 选项 ----------------

    fun setOption(category: Int, name: String, value: String) {
        _setOption(category, name, value)
    }

    fun setOption(category: Int, name: String, value: Long) {
        _setOption(category, name, value)
    }

    // ---------------- 状态/属性 ----------------

    fun getVideoWidth(): Int = mVideoWidth

    fun getVideoHeight(): Int = mVideoHeight

    fun getVideoSarNum(): Int = mVideoSarNum

    fun getVideoSarDen(): Int = mVideoSarDen

    fun setSpeed(speed: Float) {
        _setPropertyFloat(FFP_PROP_FLOAT_PLAYBACK_RATE, speed)
    }

    fun getSpeed(): Float = _getPropertyFloat(FFP_PROP_FLOAT_PLAYBACK_RATE, 0f)

    fun getVideoDecoder(): Int =
        _getPropertyLong(FFP_PROP_INT64_VIDEO_DECODER, FFP_PROPV_DECODER_UNKNOWN.toLong()).toInt()

    fun getVideoOutputFramesPerSecond(): Float = _getPropertyFloat(PROP_FLOAT_VIDEO_OUTPUT_FRAMES_PER_SECOND, 0f)

    fun getVideoDecodeFramesPerSecond(): Float = _getPropertyFloat(PROP_FLOAT_VIDEO_DECODE_FRAMES_PER_SECOND, 0f)

    fun getVideoCachedDuration(): Long = _getPropertyLong(FFP_PROP_INT64_VIDEO_CACHED_DURATION, 0)

    fun getAudioCachedDuration(): Long = _getPropertyLong(FFP_PROP_INT64_AUDIO_CACHED_DURATION, 0)

    fun getVideoCachedBytes(): Long = _getPropertyLong(FFP_PROP_INT64_VIDEO_CACHED_BYTES, 0)

    fun getAudioCachedBytes(): Long = _getPropertyLong(FFP_PROP_INT64_AUDIO_CACHED_BYTES, 0)

    fun getVideoCachedPackets(): Long = _getPropertyLong(FFP_PROP_INT64_VIDEO_CACHED_PACKETS, 0)

    fun getAudioCachedPackets(): Long = _getPropertyLong(FFP_PROP_INT64_AUDIO_CACHED_PACKETS, 0)

    fun getBitRate(): Long = _getPropertyLong(FFP_PROP_INT64_BIT_RATE, 0)

    fun getTcpSpeed(): Long = _getPropertyLong(FFP_PROP_INT64_TCP_SPEED, 0)

    fun getSeekLoadDuration(): Long = _getPropertyLong(FFP_PROP_INT64_LATEST_SEEK_LOAD_DURATION, 0)

    fun getDropFrameRate(): Float = _getPropertyFloat(FFP_PROP_FLOAT_DROP_FRAME_RATE, 0f)

    fun httphookReconnect() {
        _setPropertyLong(FFP_PROP_INT64_IMMEDIATE_RECONNECT, 1)
    }

    fun setCacheShare(share: Int) {
        _setPropertyLong(FFP_PROP_INT64_SHARE_CACHE_DATA, share.toLong())
    }

    // Kotlin 语法: 覆盖 java.lang.Object.finalize 不能带 override 关键字.
    protected fun finalize() {
        native_finalize()
    }

    // ---------------- 实例级 native 方法 (JNI 第二参数是 this) ----------------

    /**
     * fork 的 native 按 (env, this) 实现 (读 this.mNativeMediaPlayer 判断是否已释放),
     * 必须是实例方法且不能放进 companion (否则会注册到 Companion 对象上).
     */
    private external fun native_finalize()

    /**
     * 这个 fork 的 native 按 (env, this, weakThis) 三参实现——内部对 this 做
     * GetLongField/SetLongField(mNativeMediaPlayer). 必须声明为实例方法:
     * 声明成 static 会让第二个参数变成 jclass, native 在 Class 对象上做字段读写,
     * 新版 ART 下读到垃圾指针直接 SIGSEGV (NovaTV 原版同样是实例方法).
     */
    private external fun native_setup(ijkMediaPlayerThis: Any?)

    // ---------------- 事件分发 ----------------

    private class EventHandler(mp: IjkMediaPlayer, looper: Looper) : Handler(looper) {

        private val mWeakPlayer = WeakReference(mp)

        override fun handleMessage(msg: Message) {
            val player = mWeakPlayer.get()
            if (player == null || player.mNativeMediaPlayer == 0L) {
                DebugLog.w(TAG, "IjkMediaPlayer went away with unhandled events")
                return
            }

            when (msg.what) {
                MEDIA_PREPARED -> player.notifyOnPrepared()

                MEDIA_PLAYBACK_COMPLETE -> player.notifyOnCompletion()

                MEDIA_BUFFERING_UPDATE -> {
                    var bufferPosition = msg.arg1.toLong()
                    if (bufferPosition < 0) bufferPosition = 0
                    var percent: Long = 0
                    val duration = player.getDuration()
                    if (duration > 0) {
                        percent = bufferPosition * 100 / duration
                    }
                    if (percent >= 100) percent = 100
                    player.notifyOnBufferingUpdate(percent.toInt())
                }

                MEDIA_SEEK_COMPLETE -> player.notifyOnSeekComplete()

                MEDIA_SET_VIDEO_SIZE -> {
                    player.mVideoWidth = msg.arg1
                    player.mVideoHeight = msg.arg2
                    player.notifyOnVideoSizeChanged(
                        player.mVideoWidth, player.mVideoHeight,
                        player.mVideoSarNum, player.mVideoSarDen,
                    )
                }

                MEDIA_ERROR -> {
                    DebugLog.e(TAG, "Error (${msg.arg1},${msg.arg2})")
                    if (!player.notifyOnError(msg.arg1, msg.arg2)) {
                        player.notifyOnCompletion()
                    }
                }

                MEDIA_INFO -> player.notifyOnInfo(msg.arg1, msg.arg2)

                MEDIA_TIMED_TEXT -> {
                    if (msg.obj == null) {
                        player.notifyOnTimedText(null)
                        return
                    }
                    // novaTV: 过滤带 ASS 特效标签的文本事件, 只保留纯文本/位图字幕
                    val msgText = msg.obj as? String
                    if (msgText != null) {
                        if (msgText.contains("{\\fad")) {
                            player.notifyOnTimedText(null)
                            return
                        }
                        player.notifyOnTimedText(IjkTimedText(Rect(0, 0, 1, 1), msgText))
                    } else if (msg.arg1 == 2) { // bitmap
                        val data = msg.obj as? IntArray
                        val text = if (data != null && data.size == msg.arg2) {
                            IjkTimedText(data)
                        } else {
                            IjkTimedText(null as Rect?, "")
                        }
                        player.notifyOnTimedText(text)
                    }
                }

                MEDIA_NOP -> Unit

                MEDIA_SET_VIDEO_SAR -> {
                    player.mVideoSarNum = msg.arg1
                    player.mVideoSarDen = msg.arg2
                    player.notifyOnVideoSizeChanged(
                        player.mVideoWidth, player.mVideoHeight,
                        player.mVideoSarNum, player.mVideoSarDen,
                    )
                }

                else -> DebugLog.e(TAG, "Unknown message type " + msg.what)
            }
        }
    }

    // ---------------- native 反向控制 ----------------

    private var mOnControlMessageListener: OnControlMessageListener? = null

    fun setOnControlMessageListener(listener: OnControlMessageListener?) {
        mOnControlMessageListener = listener
    }

    interface OnControlMessageListener {
        fun onControlResolveSegmentUrl(segment: Int): String?
    }

    private var mOnNativeInvokeListener: OnNativeInvokeListener? = null

    fun setOnNativeInvokeListener(listener: OnNativeInvokeListener?) {
        mOnNativeInvokeListener = listener
    }

    interface OnNativeInvokeListener {

        companion object {
            const val CTRL_WILL_TCP_OPEN = 0x20001
            const val CTRL_DID_TCP_OPEN = 0x20002
            const val CTRL_WILL_HTTP_OPEN = 0x20003
            const val CTRL_WILL_LIVE_OPEN = 0x20005
            const val CTRL_WILL_CONCAT_RESOLVE_SEGMENT = 0x20007

            const val EVENT_WILL_HTTP_OPEN = 0x1
            const val EVENT_DID_HTTP_OPEN = 0x2
            const val EVENT_WILL_HTTP_SEEK = 0x3
            const val EVENT_DID_HTTP_SEEK = 0x4

            const val ARG_URL = "url"
            const val ARG_SEGMENT_INDEX = "segment_index"
            const val ARG_RETRY_COUNTER = "retry_counter"
            const val ARG_ERROR = "error"
            const val ARG_FAMILIY = "family"
            const val ARG_IP = "ip"
            const val ARG_PORT = "port"
            const val ARG_FD = "fd"
            const val ARG_OFFSET = "offset"
            const val ARG_HTTP_CODE = "http_code"
            const val ARG_FILE_SIZE = "file_size"
        }

        fun onNativeInvoke(what: Int, args: Bundle): Boolean
    }

    // ---------------- MediaCodec 解码器挑选 ----------------

    interface OnMediaCodecSelectListener {
        fun onMediaCodecSelect(mp: AbstractMediaPlayer, mimeType: String?, profile: Int, level: Int): String?
    }

    private var mOnMediaCodecSelectListener: OnMediaCodecSelectListener? = null

    fun setOnMediaCodecSelectListener(listener: OnMediaCodecSelectListener?) {
        mOnMediaCodecSelectListener = listener
    }

    override fun resetListeners() {
        super.resetListeners()
        mOnMediaCodecSelectListener = null
    }

    class DefaultMediaCodecSelector : OnMediaCodecSelectListener {

        override fun onMediaCodecSelect(mp: AbstractMediaPlayer, mimeType: String?, profile: Int, level: Int): String? {
            if (TextUtils.isEmpty(mimeType)) return null

            Log.i(TAG, String.format(Locale.US, "onSelectCodec: mime=%s, profile=%d, level=%d", mimeType, profile, level))
            val candidateCodecList = ArrayList<IjkMediaCodecInfo>()
            val numCodecs = MediaCodecList.getCodecCount()
            for (i in 0 until numCodecs) {
                val codecInfo = MediaCodecList.getCodecInfoAt(i)
                Log.d(TAG, String.format(Locale.US, "  found codec: %s", codecInfo.name))
                if (codecInfo.isEncoder) continue

                val types = codecInfo.supportedTypes ?: continue
                for (type in types) {
                    if (TextUtils.isEmpty(type)) continue
                    Log.d(TAG, String.format(Locale.US, "    mime: %s", type))
                    if (!type.equals(mimeType, ignoreCase = true)) continue

                    val candidate = IjkMediaCodecInfo.setupCandidate(codecInfo, mimeType) ?: continue
                    candidateCodecList.add(candidate)
                    Log.i(TAG, String.format(Locale.US, "candidate codec: %s rank=%d", codecInfo.name, candidate.mRank))
                    candidate.dumpProfileLevels(mimeType)
                }
            }
            if (candidateCodecList.isEmpty()) return null

            var bestCodec = candidateCodecList[0]
            for (codec in candidateCodecList) {
                if (codec.mRank > bestCodec.mRank) bestCodec = codec
            }
            if (bestCodec.mRank < IjkMediaCodecInfo.RANK_LAST_CHANCE) {
                Log.w(TAG, String.format(Locale.US, "unaccetable codec: %s", bestCodec.mCodecInfo.name))
                return null
            }
            Log.i(TAG, String.format(Locale.US, "selected codec: %s rank=%d", bestCodec.mCodecInfo.name, bestCodec.mRank))
            return bestCodec.mCodecInfo.name
        }

        companion object {
            val sInstance = DefaultMediaCodecSelector()
        }
    }

    companion object {

        private val TAG: String = IjkMediaPlayer::class.java.name

        // ---------------- 消息码 (EventHandler) ----------------

        private const val MEDIA_NOP = 0 // interface test message
        private const val MEDIA_PREPARED = 1
        private const val MEDIA_PLAYBACK_COMPLETE = 2
        private const val MEDIA_BUFFERING_UPDATE = 3
        private const val MEDIA_SEEK_COMPLETE = 4
        private const val MEDIA_SET_VIDEO_SIZE = 5
        private const val MEDIA_TIMED_TEXT = 99
        private const val MEDIA_ERROR = 100
        private const val MEDIA_INFO = 200
        private const val MEDIA_SET_VIDEO_SAR = 10001

        // ---------------- 日志级别 ----------------

        const val IJK_LOG_UNKNOWN = 0
        const val IJK_LOG_DEFAULT = 1
        const val IJK_LOG_VERBOSE = 2
        const val IJK_LOG_DEBUG = 3
        const val IJK_LOG_INFO = 4
        const val IJK_LOG_WARN = 5
        const val IJK_LOG_ERROR = 6
        const val IJK_LOG_FATAL = 7
        const val IJK_LOG_SILENT = 8

        // ---------------- 选项类别 ----------------

        const val OPT_CATEGORY_FORMAT = 1
        const val OPT_CATEGORY_CODEC = 2
        const val OPT_CATEGORY_SWS = 3
        const val OPT_CATEGORY_PLAYER = 4

        // ---------------- 像素输出格式 ----------------

        const val SDL_FCC_YV12 = 0x32315659 // YV12
        const val SDL_FCC_RV16 = 0x36315652 // RGB565
        const val SDL_FCC_RV32 = 0x32335652 // RGBX8888

        // ---------------- 属性键 ----------------

        const val PROP_FLOAT_VIDEO_DECODE_FRAMES_PER_SECOND = 10001
        const val PROP_FLOAT_VIDEO_OUTPUT_FRAMES_PER_SECOND = 10002
        const val FFP_PROP_FLOAT_PLAYBACK_RATE = 10003
        const val FFP_PROP_FLOAT_DROP_FRAME_RATE = 10007

        const val FFP_PROP_INT64_SELECTED_VIDEO_STREAM = 20001
        const val FFP_PROP_INT64_SELECTED_AUDIO_STREAM = 20002
        const val FFP_PROP_INT64_SELECTED_TIMEDTEXT_STREAM = 20011
        const val FFP_PROP_INT64_VIDEO_DECODER = 20003
        const val FFP_PROP_INT64_AUDIO_DECODER = 20004
        const val FFP_PROPV_DECODER_UNKNOWN = 0
        const val FFP_PROPV_DECODER_AVCODEC = 1
        const val FFP_PROPV_DECODER_MEDIACODEC = 2
        const val FFP_PROPV_DECODER_VIDEOTOOLBOX = 3
        const val FFP_PROP_INT64_VIDEO_CACHED_DURATION = 20005
        const val FFP_PROP_INT64_AUDIO_CACHED_DURATION = 20006
        const val FFP_PROP_INT64_VIDEO_CACHED_BYTES = 20007
        const val FFP_PROP_INT64_AUDIO_CACHED_BYTES = 20008
        const val FFP_PROP_INT64_VIDEO_CACHED_PACKETS = 20009
        const val FFP_PROP_INT64_AUDIO_CACHED_PACKETS = 20010
        const val FFP_PROP_INT64_ASYNC_STATISTIC_BUF_BACKWARDS = 20201
        const val FFP_PROP_INT64_ASYNC_STATISTIC_BUF_FORWARDS = 20202
        const val FFP_PROP_INT64_ASYNC_STATISTIC_BUF_CAPACITY = 20203
        const val FFP_PROP_INT64_TRAFFIC_STATISTIC_BYTE_COUNT = 20204
        const val FFP_PROP_INT64_CACHE_STATISTIC_PHYSICAL_POS = 20205
        const val FFP_PROP_INT64_CACHE_STATISTIC_FILE_FORWARDS = 20206
        const val FFP_PROP_INT64_CACHE_STATISTIC_FILE_POS = 20207
        const val FFP_PROP_INT64_CACHE_STATISTIC_COUNT_BYTES = 20208
        const val FFP_PROP_INT64_LOGICAL_FILE_SIZE = 20209
        const val FFP_PROP_INT64_SHARE_CACHE_DATA = 20210
        const val FFP_PROP_INT64_BIT_RATE = 20100
        const val FFP_PROP_INT64_TCP_SPEED = 20200
        const val FFP_PROP_INT64_LATEST_SEEK_LOAD_DURATION = 20300
        const val FFP_PROP_INT64_IMMEDIATE_RECONNECT = 20211

        // ---------------- so 加载 ----------------

        /** 默认 loader: so 打进 APK 时按标准路径加载 (ubox 的 so 走 IjkCore, 不走这里). */
        private val sLocalLibLoader = object : IjkLibLoader {
            override fun loadLibrary(libName: String) {
                System.loadLibrary(libName)
            }
        }

        @Volatile
        private var mIsLibLoaded = false

        /**
         * 按依赖顺序加载 ijk 的三个 so (ffmpeg → sdl → player).
         * 失败直接抛出 (原版吞掉异常会把失败永久锁死, 这里交给调用方处理),
         * 成功后本进程内不再重复加载.
         */
        fun loadLibrariesOnce(libLoader: IjkLibLoader?) {
            synchronized(IjkMediaPlayer::class.java) {
                if (mIsLibLoaded) return
                val loader = libLoader ?: sLocalLibLoader
                loader.loadLibrary("ijkffmpeg")
                loader.loadLibrary("ijksdl")
                loader.loadLibrary("player")
                mIsLibLoaded = true
            }
        }

        @Volatile
        private var mIsNativeInitialized = false

        @Volatile
        private var dotPort: Int = 0

        @Volatile
        private var dotOpen: Boolean = false

        private fun initNativeOnce() {
            synchronized(IjkMediaPlayer::class.java) {
                if (!mIsNativeInitialized) {
                    native_init()
                    native_setDot(if (dotOpen) dotPort else 0)
                    mIsNativeInitialized = true
                }
            }
        }

        fun setDotPort(open: Boolean, port: Int) {
            dotOpen = open
            dotPort = port
        }

        fun toggleDotPort(open: Boolean) {
            dotOpen = open
            if (mIsNativeInitialized) {
                native_setDot(if (dotOpen) dotPort else 0)
            }
        }

        fun getColorFormatName(mediaCodecColorFormat: Int): String? =
            _getColorFormatName(mediaCodecColorFormat)

        // ---------------- native 回调入口 (按名调用, 签名不可改) ----------------

        /** 播放事件入口: 弱引用取回实例后转投 [EventHandler]. */
        @CalledByNative
        @JvmStatic
        private fun postEventFromNative(weakThiz: Any?, what: Int, arg1: Int, arg2: Int, obj: Any?) {
            if (weakThiz == null) return
            val mp = (weakThiz as WeakReference<*>).get() as? IjkMediaPlayer ?: return

            if (what == MEDIA_INFO && arg1 == AbstractMediaPlayer.MEDIA_INFO_STARTED_AS_NEXT) {
                mp.start()
            }
            mp.mEventHandler?.let {
                val m = it.obtainMessage(what, arg1, arg2, obj)
                it.sendMessage(m)
            }
        }

        /** native 侧的反向控制 (http 分段重定向等). */
        @CalledByNative
        @JvmStatic
        private fun onNativeInvoke(weakThiz: Any?, what: Int, args: Bundle?): Boolean {
            DebugLog.ifmt(TAG, "onNativeInvoke %d", what)
            if (weakThiz == null || weakThiz !is WeakReference<*>) {
                throw IllegalStateException("<null weakThiz>.onNativeInvoke()")
            }
            val player = weakThiz.get() as? IjkMediaPlayer
                ?: throw IllegalStateException("<null weakPlayer>.onNativeInvoke()")

            val listener = player.mOnNativeInvokeListener
            if (listener != null && args != null && listener.onNativeInvoke(what, args)) return true

            if (what == OnNativeInvokeListener.CTRL_WILL_CONCAT_RESOLVE_SEGMENT && args != null) {
                val onControlMessageListener = player.mOnControlMessageListener ?: return false
                val segmentIndex = args.getInt(OnNativeInvokeListener.ARG_SEGMENT_INDEX, -1)
                if (segmentIndex < 0) {
                    throw IllegalArgumentException("onNativeInvoke(invalid segment index)")
                }
                val newUrl = onControlMessageListener.onControlResolveSegmentUrl(segmentIndex)
                    ?: throw RuntimeException(java.io.IOException("onNativeInvoke() = <NULL newUrl>"))
                args.putString(OnNativeInvokeListener.ARG_URL, newUrl)
                return true
            }
            return false
        }

        /** native 挑选硬解码器组件时回调. */
        @CalledByNative
        @JvmStatic
        private fun onSelectCodec(weakThiz: Any?, mimeType: String?, profile: Int, level: Int): String? {
            if (weakThiz == null || weakThiz !is WeakReference<*>) return null
            val player = weakThiz.get() as? IjkMediaPlayer ?: return null

            val listener = player.mOnMediaCodecSelectListener ?: DefaultMediaCodecSelector.sInstance
            return listener.onMediaCodecSelect(player, mimeType, profile, level)
        }

        // ---------------- 静态 native 方法 ----------------

        @JvmStatic
        private external fun native_init()

        @JvmStatic
        external fun native_profileBegin(libName: String)

        @JvmStatic
        external fun native_profileEnd()

        @JvmStatic
        external fun native_setLogLevel(level: Int)

        @JvmStatic
        external fun native_setReqLevel(level: Int)

        @JvmStatic
        external fun native_setDot(port: Int)

        @JvmStatic
        private external fun _getColorFormatName(mediaCodecColorFormat: Int): String?
    }
}
