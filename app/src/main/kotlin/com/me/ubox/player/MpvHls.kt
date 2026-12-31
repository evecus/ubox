package com.me.ubox.player

import android.util.Log
import com.me.ubox.data.Ctx
import com.me.ubox.data.Http
import java.io.File
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * mpv 的 HLS 播放列表静态化预处理.
 *
 * 背景: 服务器对请求指纹区别对待很常见 (芒果系 CDN 尤甚) —— OkHttp (Exo 数据源同指纹)
 * 拿到的是完整 VOD 播放列表 (真实时长, 全部分片), 而 mpv/ffmpeg 自己发的请求被判定为
 * 爬虫, 返回降级的滑动窗口 (每次只有 1~2 个分片, 无 EXT-X-ENDLIST). ffmpeg 的 hls
 * demuxer 只认 ENDLIST (忽略 EXT-X-PLAYLIST-TYPE), 于是 mpv 走 live 模式:
 * duration=窗口长度, time-pos 随窗口滚动周期性回跳, 进度条永远不对.
 *
 * 处理: 用 OkHttp 按 Exo 同款请求头抓取播放列表, 判定为静态列表后:
 *   - 相对地址 (分片 / KEY / MAP) 重写为绝对;
 *   - 无 ENDLIST 时补上, 让 ffmpeg 按 VOD 处理 (真实时长 + 全程可 seek);
 *   - 落盘 cacheDir, 以本地文件交给 mpv.
 * 判定为真直播 (列表两次抓取内容不同) / 抓取失败 / 非 HLS → 原样返回, 行为与直连一致.
 *
 * 仅点播引擎 (MpvEngine(live=false)) 调用; 直播引擎直接加载, 不做快照.
 */
object MpvHls {

    private const val TAG = "MpvHls"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 判定是否 HLS 地址 (对齐 PlayerHttp.inferMimeType 的本地代理标记 + 直接 .m3u8). */
    fun isHls(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains("do=m3u8") ||
            lower.contains("do=live") || lower.contains("go=live")
    }

    /**
     * 异步把 [url] 转成最终交给 mpv 的地址 (原样或本地快照文件), 完成后回调 [onReady].
     * 任何失败都回落到原地址, 保证播放永不因预处理失败而中断.
     */
    fun prepare(url: String, ua: String, headers: Map<String, String>, onReady: (String) -> Unit) {
        if (!isHls(url) || url.startsWith("file:") || url.startsWith("/")) {
            onReady(url)
            return
        }
        scope.launch {
            // 本机代理 (go=live / do=js) 已经把列表规范化, 两个引擎拿到相同内容, 无需快照.
            val result = if (url.contains("127.0.0.1") || url.contains("localhost")) {
                url
            } else {
                runCatching { snapshot(url, ua, headers) }
                    .onFailure { Log.w(TAG, "snapshot failed, direct load: $it") }
                    .getOrNull() ?: url
            }
            onReady(result)
        }
    }

    /** 返回本地快照路径; 无法静态化时返回 null (调用方回落原地址). */
    private suspend fun snapshot(url: String, ua: String, headers: Map<String, String>): String? {
        var base = url
        var text = Http.getText(url, ua, headers) ?: return null
        Log.i(TAG, "fetched playlist: ${text.length}B from $base")
        // master → 取最高码率变体, 最多跟两层 (变体仍是 master 时放弃).
        repeat(2) {
            if (!text.contains("#EXT-X-STREAM-INF")) return@repeat
            val variant = bestVariant(text, base) ?: return null
            text = Http.getText(variant, ua, headers) ?: return null
            base = variant
        }
        if (text.contains("#EXT-X-STREAM-INF")) return null

        val hasEnd = text.contains("#EXT-X-ENDLIST")
        val typeVod = text.contains(Regex("#EXT-X-PLAYLIST-TYPE\\s*:\\s*VOD", RegexOption.IGNORE_CASE))
        val static = when {
            hasEnd -> true
            typeVod -> true
            else -> {
                // 无任何 VOD 标记: 1.5s 后重抓一次, 内容不变 → 静态列表; 在变 → 真直播, 不碰.
                delay(1500)
                val again = Http.getText(base, ua, headers)
                val stable = again != null && again == text
                if (!stable) Log.i(TAG, "playlist keeps changing, treat as live")
                stable
            }
        }
        if (!static) return null

        // 相对地址 → 绝对 (分片行 / EXT-X-KEY / EXT-X-MAP 的 URI 属性).
        val out = StringBuilder(text.length + 64)
        var segs = 0
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            val t = line.trim()
            when {
                t.isEmpty() -> {}
                t.startsWith("#EXT-X-KEY") || t.startsWith("#EXT-X-MAP") -> {
                    out.appendLine(absolutizeUriAttr(t, base))
                }
                t.startsWith("#") -> out.appendLine(line)
                else -> {
                    out.appendLine(absolutize(t, base))
                    segs++
                }
            }
        }
        if (!hasEnd) out.appendLine("#EXT-X-ENDLIST")

        val dir = File(Ctx.app.cacheDir, "mpv_hls").also { it.mkdirs() }
        // 只留最近 8 份快照, 防止无限增长.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { it.delete() }
        val file = File(dir, "${md5(base)}.m3u8")
        file.writeText(out.toString())
        Log.i(TAG, "static playlist ready: segs=$segs hasEnd=$hasEnd typeVod=$typeVod -> ${file.name}")
        return file.absolutePath
    }

    /** master 列表里取 BANDWIDTH 最高的变体地址 (与 ExoPlayer 的选流规则一致). */
    private fun bestVariant(text: String, base: String): String? {
        var bw = -1L
        var best: Pair<Long, String>? = null
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                bw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } else if (line.isNotEmpty() && !line.startsWith("#") && bw >= 0) {
                val cur = best
                if (cur == null || bw > cur.first) best = bw to line
                bw = -1L
            }
        }
        return best?.second?.let { absolutize(it, base) }
    }

    /** 相对/绝对引用统一基于播放列表地址解析为绝对 URL (已是绝对则原样返回). */
    private fun absolutize(ref: String, base: String): String = try {
        URL(base).toURI().resolve(ref.trim()).toString()
    } catch (_: Exception) {
        ref
    }

    /** 处理 `#EXT-X-KEY:...URI="..."` / `#EXT-X-MAP:...URI="..."` 内的 URI 属性. */
    private fun absolutizeUriAttr(line: String, base: String): String {
        val regex = Regex("URI=\"([^\"]*)\"")
        return regex.replace(line) { m ->
            "URI=\"${absolutize(m.groupValues[1], base)}\""
        }
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
