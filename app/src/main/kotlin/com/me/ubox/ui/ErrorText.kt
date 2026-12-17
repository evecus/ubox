package com.me.ubox.ui

import androidx.media3.common.PlaybackException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 统一把异常 / 播放器错误码翻译成简短中文, 界面上不再出现 Java 类名与英文错误码.
 */
object ErrorText {

    /** 任意异常 -> 简短中文 (找不到已知类型时返回 [fallback]). */
    fun of(t: Throwable?, fallback: String = "出错了, 请重试"): String {
        if (t == null) return fallback
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            when (cur) {
                is UnknownHostException -> return "网络不可用或域名无法解析"
                is SocketTimeoutException -> return "连接超时, 请检查网络"
                is ConnectException -> return "无法连接服务器"
                is SSLException -> return "安全连接失败"
                is FileNotFoundException -> return "资源不存在"
                is java.util.concurrent.CancellationException -> return fallback
                is IOException -> {
                    val m = cur.message.orEmpty()
                    if (m.contains("Canceled", true)) return "已取消"
                    if (m.contains("timeout", true)) return "连接超时, 请检查网络"
                }
            }
            cur = cur.cause
            depth++
        }
        return fallback
    }

    /** 播放器错误 -> 简短中文. */
    fun playback(e: PlaybackException): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "网络连接失败, 请检查网络"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "播放地址无法访问"
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "播放地址已失效或无权访问"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> "播放地址无效或已失效"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "视频解码失败"
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> "直播已落后, 请重试"
        PlaybackException.ERROR_CODE_TIMEOUT -> "播放超时, 请重试"
        else -> "播放失败, 请重试或换源"
    }
}
