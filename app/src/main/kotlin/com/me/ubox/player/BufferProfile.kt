package com.me.ubox.player

import android.app.ActivityManager
import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl

/**
 * 缓冲参数 (media3 默认: 50s/50s, 起播 1s, 卡顿后恢复 2s, 不保留已播缓冲).
 *
 * 点播: 多缓一些抗抖动, 内存充裕时保留 10s 已播内容让短回退不用重新下载;
 * 直播: 缓冲再多也超不过直播窗口, 收小即可.
 * 字节上限按应用可用堆内存收紧, 低内存盒子上避免 OOM.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object BufferProfile {

    fun loadControl(context: Context, live: Boolean): LoadControl {
        val heapMb = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass
        val targetMb = if (live) (heapMb / 4).coerceIn(24, 48) else (heapMb / 2).coerceIn(48, 144)
        val builder = DefaultLoadControl.Builder()
            .setTargetBufferBytes(targetMb * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
        if (live) {
            builder.setBufferDurationsMs(30_000, 30_000, 1_000, 2_000)
        } else {
            builder.setBufferDurationsMs(50_000, 120_000, 1_000, 3_000)
            // 已播缓冲也占同一份字节额度: 额度小时保留它, 高码率片源会没地方往前缓冲.
            if (targetMb >= 96) builder.setBackBuffer(10_000, true)
        }
        return builder.build()
    }
}
