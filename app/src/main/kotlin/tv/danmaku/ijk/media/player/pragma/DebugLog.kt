package tv.danmaku.ijk.media.player.pragma

import android.util.Log
import java.util.Locale

/** ijkplayer Java 层日志工具 (对照原版 DebugLog.java). */
object DebugLog {

    val ENABLE_ERROR = Pragma.ENABLE_VERBOSE
    val ENABLE_INFO = Pragma.ENABLE_VERBOSE
    val ENABLE_WARN = Pragma.ENABLE_VERBOSE
    val ENABLE_DEBUG = Pragma.ENABLE_VERBOSE
    val ENABLE_VERBOSE = Pragma.ENABLE_VERBOSE

    fun e(tag: String, msg: String) {
        if (ENABLE_ERROR) Log.e(tag, msg)
    }

    fun e(tag: String, msg: String, tr: Throwable) {
        if (ENABLE_ERROR) Log.e(tag, msg, tr)
    }

    fun efmt(tag: String, fmt: String, vararg args: Any?) {
        if (ENABLE_ERROR) Log.e(tag, String.format(Locale.US, fmt, *args))
    }

    fun i(tag: String, msg: String) {
        if (ENABLE_INFO) Log.i(tag, msg)
    }

    fun i(tag: String, msg: String, tr: Throwable) {
        if (ENABLE_INFO) Log.i(tag, msg, tr)
    }

    fun ifmt(tag: String, fmt: String, vararg args: Any?) {
        if (ENABLE_INFO) Log.i(tag, String.format(Locale.US, fmt, *args))
    }

    fun w(tag: String, msg: String) {
        if (ENABLE_WARN) Log.w(tag, msg)
    }

    fun w(tag: String, msg: String, tr: Throwable) {
        if (ENABLE_WARN) Log.w(tag, msg, tr)
    }

    fun wfmt(tag: String, fmt: String, vararg args: Any?) {
        if (ENABLE_WARN) Log.w(tag, String.format(Locale.US, fmt, *args))
    }

    fun d(tag: String, msg: String) {
        if (ENABLE_DEBUG) Log.d(tag, msg)
    }

    fun d(tag: String, msg: String, tr: Throwable) {
        if (ENABLE_DEBUG) Log.d(tag, msg, tr)
    }

    fun dfmt(tag: String, fmt: String, vararg args: Any?) {
        if (ENABLE_DEBUG) Log.d(tag, String.format(Locale.US, fmt, *args))
    }

    fun v(tag: String, msg: String) {
        if (ENABLE_VERBOSE) Log.v(tag, msg)
    }

    fun v(tag: String, msg: String, tr: Throwable) {
        if (ENABLE_VERBOSE) Log.v(tag, msg, tr)
    }

    fun vfmt(tag: String, fmt: String, vararg args: Any?) {
        if (ENABLE_VERBOSE) Log.v(tag, String.format(Locale.US, fmt, *args))
    }

    fun printStackTrace(e: Throwable) {
        if (ENABLE_WARN) e.printStackTrace()
    }

    fun printCause(e: Throwable) {
        var t = e
        if (ENABLE_WARN) {
            t.cause?.let { t = it }
            printStackTrace(t)
        }
    }
}
