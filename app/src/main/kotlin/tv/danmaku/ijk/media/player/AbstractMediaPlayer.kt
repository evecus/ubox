package tv.danmaku.ijk.media.player

import tv.danmaku.ijk.media.player.misc.IMediaDataSource

/**
 * ijkplayer Java 层基类 (对照原版 AbstractMediaPlayer.java, 含原版 IMediaPlayer
 * 接口的监听器定义与常量; ubox 只对接 [IjkMediaPlayer], 不再保留整个接口).
 */
abstract class AbstractMediaPlayer {

    companion object {
        // ---------------- 媒体信息常量 (对照原版 IMediaPlayer.java) ----------------

        const val MEDIA_INFO_UNKNOWN = 1
        const val MEDIA_INFO_STARTED_AS_NEXT = 2
        const val MEDIA_INFO_VIDEO_RENDERING_START = 3
        const val MEDIA_INFO_VIDEO_TRACK_LAGGING = 700
        const val MEDIA_INFO_BUFFERING_START = 701
        const val MEDIA_INFO_BUFFERING_END = 702
        const val MEDIA_INFO_NETWORK_BANDWIDTH = 703
        const val MEDIA_INFO_BAD_INTERLEAVING = 800
        const val MEDIA_INFO_NOT_SEEKABLE = 801
        const val MEDIA_INFO_METADATA_UPDATE = 802
        const val MEDIA_INFO_TIMED_TEXT_ERROR = 900
        const val MEDIA_INFO_UNSUPPORTED_SUBTITLE = 901
        const val MEDIA_INFO_SUBTITLE_TIMED_OUT = 902
        const val MEDIA_INFO_VIDEO_ROTATION_CHANGED = 10001
        const val MEDIA_INFO_AUDIO_RENDERING_START = 10002
        const val MEDIA_INFO_AUDIO_DECODED_START = 10003
        const val MEDIA_INFO_VIDEO_DECODED_START = 10004
        const val MEDIA_INFO_OPEN_INPUT = 10005
        const val MEDIA_INFO_FIND_STREAM_INFO = 10006
        const val MEDIA_INFO_COMPONENT_OPEN = 10007
        const val MEDIA_INFO_VIDEO_SEEK_RENDERING_START = 10008
        const val MEDIA_INFO_AUDIO_SEEK_RENDERING_START = 10009
        const val MEDIA_INFO_MEDIA_ACCURATE_SEEK_COMPLETE = 10100

        const val MEDIA_ERROR_UNKNOWN = 1
        const val MEDIA_ERROR_SERVER_DIED = 100
        const val MEDIA_ERROR_NOT_VALID_FOR_PROGRESSIVE_PLAYBACK = 200
        const val MEDIA_ERROR_IO = -1004
        const val MEDIA_ERROR_MALFORMED = -1007
        const val MEDIA_ERROR_UNSUPPORTED = -1010
        const val MEDIA_ERROR_TIMED_OUT = -110
    }

    // ---------------- 监听器 ----------------

    fun interface OnPreparedListener {
        fun onPrepared(mp: AbstractMediaPlayer)
    }

    fun interface OnCompletionListener {
        fun onCompletion(mp: AbstractMediaPlayer)
    }

    fun interface OnBufferingUpdateListener {
        fun onBufferingUpdate(mp: AbstractMediaPlayer, percent: Int)
    }

    fun interface OnSeekCompleteListener {
        fun onSeekComplete(mp: AbstractMediaPlayer)
    }

    fun interface OnVideoSizeChangedListener {
        fun onVideoSizeChanged(mp: AbstractMediaPlayer, width: Int, height: Int, sarNum: Int, sarDen: Int)
    }

    fun interface OnErrorListener {
        fun onError(mp: AbstractMediaPlayer, what: Int, extra: Int): Boolean
    }

    fun interface OnInfoListener {
        fun onInfo(mp: AbstractMediaPlayer, what: Int, extra: Int): Boolean
    }

    fun interface OnTimedTextListener {
        fun onTimedText(mp: AbstractMediaPlayer, text: IjkTimedText?)
    }

    // ---------------- 监听器注册 ----------------

    private var mOnPreparedListener: OnPreparedListener? = null
    private var mOnCompletionListener: OnCompletionListener? = null
    private var mOnBufferingUpdateListener: OnBufferingUpdateListener? = null
    private var mOnSeekCompleteListener: OnSeekCompleteListener? = null
    private var mOnVideoSizeChangedListener: OnVideoSizeChangedListener? = null
    private var mOnErrorListener: OnErrorListener? = null
    private var mOnInfoListener: OnInfoListener? = null
    private var mOnTimedTextListener: OnTimedTextListener? = null

    fun setOnPreparedListener(listener: OnPreparedListener?) {
        mOnPreparedListener = listener
    }

    fun setOnCompletionListener(listener: OnCompletionListener?) {
        mOnCompletionListener = listener
    }

    fun setOnBufferingUpdateListener(listener: OnBufferingUpdateListener?) {
        mOnBufferingUpdateListener = listener
    }

    fun setOnSeekCompleteListener(listener: OnSeekCompleteListener?) {
        mOnSeekCompleteListener = listener
    }

    fun setOnVideoSizeChangedListener(listener: OnVideoSizeChangedListener?) {
        mOnVideoSizeChangedListener = listener
    }

    fun setOnErrorListener(listener: OnErrorListener?) {
        mOnErrorListener = listener
    }

    fun setOnInfoListener(listener: OnInfoListener?) {
        mOnInfoListener = listener
    }

    fun setOnTimedTextListener(listener: OnTimedTextListener?) {
        mOnTimedTextListener = listener
    }

    open fun resetListeners() {
        mOnPreparedListener = null
        mOnBufferingUpdateListener = null
        mOnCompletionListener = null
        mOnSeekCompleteListener = null
        mOnVideoSizeChangedListener = null
        mOnErrorListener = null
        mOnInfoListener = null
        mOnTimedTextListener = null
    }

    // ---------------- 内部回调 ----------------

    protected fun notifyOnPrepared() {
        mOnPreparedListener?.onPrepared(this)
    }

    protected fun notifyOnCompletion() {
        mOnCompletionListener?.onCompletion(this)
    }

    protected fun notifyOnBufferingUpdate(percent: Int) {
        mOnBufferingUpdateListener?.onBufferingUpdate(this, percent)
    }

    protected fun notifyOnSeekComplete() {
        mOnSeekCompleteListener?.onSeekComplete(this)
    }

    protected fun notifyOnVideoSizeChanged(width: Int, height: Int, sarNum: Int, sarDen: Int) {
        mOnVideoSizeChangedListener?.onVideoSizeChanged(this, width, height, sarNum, sarDen)
    }

    protected fun notifyOnError(what: Int, extra: Int): Boolean =
        mOnErrorListener?.onError(this, what, extra) == true

    protected fun notifyOnInfo(what: Int, extra: Int): Boolean =
        mOnInfoListener?.onInfo(this, what, extra) == true

    protected fun notifyOnTimedText(text: IjkTimedText?) {
        mOnTimedTextListener?.onTimedText(this, text)
    }

    /** 自定义数据源: 默认不支持, 由具体内核覆写. */
    open fun setDataSource(mediaDataSource: IMediaDataSource) {
        throw UnsupportedOperationException()
    }
}
