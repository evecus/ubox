package com.me.ubox.player

import android.util.Log
import com.me.ubox.data.Ctx
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 播放内核统一日志落盘: 追加写入 filesDir/engine.log (设置页"查看引擎日志"读取).
 * 用途: TV 盒子上没有 adb, 排查 mpv 渲染/解码问题时直接在设置页看日志.
 *
 * 写入策略:
 *   - 同步 append (调用频率低: mpv 侧只落 INFO 及以上级别, 见 MpvEngine 的 LogObserver);
 *   - 文件超过 512KB 时截断保留后半段, 防止无限增长 (ConfigCleaner 清缓存时也会删它).
 */
object PlayerLog {

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 写一条日志: 同时落 logcat 与 engine.log. */
    fun write(tag: String, message: String) {
        Log.i(tag, message)
        try {
            val file = File(Ctx.app.filesDir, "engine.log")
            if (file.length() > 512 * 1024) {
                val bytes = file.readBytes()
                file.writeBytes(bytes.copyOfRange(bytes.size / 2, bytes.size))
            }
            file.appendText("[${fmt.format(Date())}][$tag] $message\n")
        } catch (_: Exception) {
        }
    }
}
