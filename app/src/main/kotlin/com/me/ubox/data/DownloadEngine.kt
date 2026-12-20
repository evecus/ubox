package com.me.ubox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * 单集下载引擎.
 *
 * 流程 (对照点播播放链 [PlayResolver]):
 *   1. PlayResolver.resolve 拿到真实 url + headers;
 *   2. 若 m3u8: 抓 playlist → 展开 master → 下载分片/密钥 → 重写索引为本地相对路径 → 落盘,
 *      返回本地 index.m3u8 路径 (ExoPlayer 可直接播本地 m3u8);
 *   3. 若直链 (mp4/flv/...): 流式下载到单个文件.
 *
 * [shouldStop] 由服务注入, 每个分片/每次写入前检查, 支持暂停/取消/任务切换.
 * [onProgress] 回调 0..100 与已下载字节.
 */
object DownloadEngine {

    class Canceled : Exception("download canceled")

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0L, TimeUnit.SECONDS) // 单集可能很大, 不设总时限; 由 shouldStop 控制
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** 下载一集, 返回本地文件路径 (m3u8 索引或媒体文件). */
    suspend fun download(
        site: Site,
        flag: String,
        url: String,
        outDir: File,
        onProgress: (percent: Int, bytes: Long) -> Unit,
        shouldStop: () -> Boolean,
    ): String = withContext(Dispatchers.IO) {
        if (shouldStop()) throw Canceled()

        val info = PlayResolver.resolve(site, flag, url)
            ?: throw IllegalStateException("无法解析播放地址")
        val headers = info.headers
        val isM3u8 = isM3u8Url(info.url)

        if (isM3u8) {
            downloadHls(info.url, headers, outDir, onProgress, shouldStop)
        } else {
            downloadFile(info.url, headers, outDir, onProgress, shouldStop)
        }
    }

    private fun isM3u8Url(url: String): Boolean {
        // 本地代理地址: http://127.0.0.1:9978/proxy?do=m3u8&url=<真实地址>
        // path 是 /proxy 没有扩展名, 真实 m3u8 藏在 url= 参数里, 与播放器 inferMimeType 同逻辑.
        val lower = url.lowercase()
        if (lower.contains("do=m3u8") || lower.contains("do=live")) return true
        val decoded = try {
            URLDecoder.decode(url, "UTF-8").lowercase()
        } catch (_: Exception) {
            lower
        }
        return decoded.endsWith(".m3u8") || decoded.contains(".m3u8")
    }

    /** 从本地代理地址里取出 url= 参数编码的真实地址, 用于修正分片相对路径的 base. */
    private fun realMediaUrl(url: String): String {
        if (!url.contains("/proxy")) return url
        val q = url.substringAfter('?', "")
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == "url") {
                val real = try {
                    URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                } catch (_: Exception) {
                    pair.substring(eq + 1)
                }
                if (real.startsWith("http")) return real
            }
        }
        return url
    }

    // ------------------------------------------------------------------ HLS

    private fun downloadHls(
        masterUrl: String,
        headers: Map<String, String>,
        outDir: File,
        onProgress: (Int, Long) -> Unit,
        shouldStop: () -> Boolean,
    ): String {
        outDir.mkdirs()
        var playlistUrl = masterUrl
        var text = fetchText(masterUrl, headers) ?: throw IllegalStateException("下载失败: 无法获取 m3u8")

        // master playlist: 含 #EXT-X-STREAM-INF → 选第一个 (最高) variant.
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variant = variantUrl(text, playlistUrl)
                ?: throw IllegalStateException("下载失败: m3u8 无可用线路")
            playlistUrl = variant
            text = fetchText(playlistUrl, headers) ?: throw IllegalStateException("下载失败: 无法获取分片列表")
        }

        // 分片相对路径要基于真实媒体地址, 不能用 /proxy 代理地址做 base.
        val mediaUrl = realMediaUrl(playlistUrl)
        val base = mediaUrl.substringBeforeLast('/') + "/"
        val lines = text.lines().toMutableList()
        val segNames = mutableListOf<String>()
        var totalBytes = 0L
        var doneBytes = 0L

        // 收集分片 URL (相对路径转绝对). 先收集是为了算总数, 报告中用分片数百分比.
        val segTasks = mutableListOf<Pair<Int, String>>() // line index -> absolute url
        for (i in lines.indices) {
            val raw = lines[i].trim()
            if (raw.isEmpty() || raw.startsWith("#")) continue
            segTasks.add(i to resolveUrl(base, raw))
        }
        if (segTasks.isEmpty()) throw IllegalStateException("下载失败: m3u8 无分片")
        totalBytes = segTasks.size.toLong()

        // AES-128 密钥: 下载到本地并改写 KEY URI.
        for (i in lines.indices) {
            if (shouldStop()) throw Canceled()
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-KEY") && line.contains("URI=")) {
                val uri = attrValue(line, "URI") ?: continue
                val method = attrValue(line, "METHOD") ?: "AES-128"
                if (method.equals("NONE", ignoreCase = true)) continue
                val keyUrl = resolveUrl(base, uri)
                val keyName = "key_${i}.bin"
                val keyFile = File(outDir, keyName)
                if (!keyFile.exists()) {
                    val bytes = fetchBytes(keyUrl, headers) ?: throw IllegalStateException("下载失败: 密钥获取失败")
                    keyFile.writeBytes(bytes)
                }
                lines[i] = line.replace("URI=\"$uri\"", "URI=\"$keyName\"")
                    .replace("URI=$uri", "URI=\"$keyName\"")
            }
        }

        // 下载分片. 已在本地且非空的跳过 (断点续传粒度 = 分片).
        for ((lineIdx, segUrl) in segTasks) {
            if (shouldStop()) throw Canceled()
            val name = "seg_${segNames.size}.ts"
            val segFile = File(outDir, name)
            if (!segFile.exists() || segFile.length() == 0L) {
                val bytes = fetchBytes(segUrl, headers)
                    ?: throw IllegalStateException("下载失败: 分片 ${segNames.size + 1} 获取失败")
                FileOutputStream(segFile).use { it.write(bytes) }
            }
            segNames.add(name)
            lines[lineIdx] = name // 重写为相对文件名
            doneBytes++
            onProgress(((doneBytes * 100) / totalBytes).toInt().coerceIn(0, 100), segFile.length())
        }

        // 写出本地索引 (移除 master 层, 已是 media playlist).
        val indexFile = File(outDir, "index.m3u8")
        indexFile.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        onProgress(100, doneBytes)
        return indexFile.absolutePath
    }

    /** 从 master 文本里取第一个 variant 的绝对 URL. */
    private fun variantUrl(text: String, masterUrl: String): String? {
        val base = realMediaUrl(masterUrl).substringBeforeLast('/') + "/"
        val ls = text.lines()
        for (i in ls.indices) {
            if (ls[i].trim().startsWith("#EXT-X-STREAM-INF")) {
                for (j in i + 1 until ls.size) {
                    val u = ls[j].trim()
                    if (u.isNotEmpty() && !u.startsWith("#")) return resolveUrl(base, u)
                }
            }
        }
        return null
    }

    private fun attrValue(line: String, key: String): String? {
        val i = line.indexOf("$key=")
        if (i < 0) return null
        var v = line.substring(i + key.length + 1).trim()
        if (v.startsWith("\"") || v.startsWith("'")) {
            val q = v[0]
            v = v.substring(1)
            val e = v.indexOf(q)
            if (e >= 0) v = v.substring(0, e)
        } else {
            v = v.substringWhile { it != ',' && !it.isWhitespace() }
        }
        return v.ifEmpty { null }
    }

    private fun String.substringWhile(pred: (Char) -> Boolean): String {
        val sb = StringBuilder()
        for (c in this) { if (!pred(c)) break; sb.append(c) }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 单文件

    private fun downloadFile(
        url: String,
        headers: Map<String, String>,
        outDir: File,
        onProgress: (Int, Long) -> Unit,
        shouldStop: () -> Boolean,
    ): String {
        outDir.mkdirs()
        val ext = guessExt(url)
        val file = File(outDir, "video.$ext")
        val request = req(url, headers)
        client.newCall(request).execute().use { resp ->
            if (resp.code !in 200..299) throw IllegalStateException("下载失败: HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("下载失败: 空响应")
            val total = body.contentLength()
            var read = 0L
            FileOutputStream(file).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (shouldStop()) throw Canceled()
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        read += n
                        val pct = if (total > 0) ((read * 100) / total).toInt() else 0
                        onProgress(pct.coerceIn(0, 100), read)
                    }
                }
            }
        }
        onProgress(100, file.length())
        return file.absolutePath
    }

    private fun guessExt(url: String): String {
        val u = url.substringBefore('?').lowercase()
        return when {
            u.endsWith(".mp4") -> "mp4"
            u.endsWith(".flv") -> "flv"
            u.endsWith(".mkv") -> "mkv"
            u.endsWith(".webm") -> "webm"
            u.endsWith(".ts") -> "ts"
            u.endsWith(".m4v") -> "m4v"
            else -> "mp4"
        }
    }

    // ------------------------------------------------------------------ HTTP helpers

    private fun resolveUrl(base: String, ref: String): String {
        return try {
            if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) ref
            else URI(base).resolve(ref).toString()
        } catch (_: Exception) {
            if (ref.startsWith("/")) {
                val scheme = base.substringBefore("://")
                val host = base.substringAfter("://").substringBefore('/')
                "$scheme://$host$ref"
            } else base + ref
        }
    }

    private fun req(url: String, headers: Map<String, String>): Request {
        val b = Request.Builder().url(url)
        for ((k, v) in headers) {
            if (!k.equals("User-Agent", ignoreCase = true)) b.header(k, v)
        }
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: Http.DEFAULT_UA
        b.header("User-Agent", ua)
        return b.get().build()
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? =
        fetchBytes(url, headers)?.let { Http.decodeBody(it) }

    private fun fetchBytes(url: String, headers: Map<String, String>): ByteArray? = try {
        client.newCall(req(url, headers)).execute().use { resp ->
            if (resp.code !in 200..299) null else resp.body?.bytes()
        }
    } catch (_: Exception) { null }
}
